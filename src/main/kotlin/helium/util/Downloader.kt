package helium.util

import arc.files.Fi
import arc.func.Cons
import arc.graphics.Pixmap
import arc.graphics.Texture
import arc.graphics.g2d.TextureRegion
import arc.scene.style.Drawable
import arc.scene.style.TextureRegionDrawable
import helium.net.Http
import arc.util.Log
import arc.util.io.Streams.OptimizedByteArrayOutputStream
import kotlinx.coroutines.*
import java.io.OutputStream
import java.lang.InterruptedException
import java.lang.Runnable
import java.lang.Thread
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

object Downloader {
  const val MAX_RETRY: Int = 5

  var debugInfo = false

  private const val RETRY_DELAY_MS: Long = 250L
  private const val BUFFER_SIZE: Int = 8192

  private val scope: CoroutineScope = CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineName("helium-downloader")
  )

  // 保留上游公开镜像 API 的兼容层；新的路由池仍由 helium.net.Http 管理。
  private val legacyMirrors = LinkedHashMap<String, String>()
  @Volatile
  private var legacyMirrorList: List<Pair<String, String>> = emptyList()

  fun setMirror(source: String, to: String) {
    synchronized(legacyMirrors) {
      legacyMirrors[source] = to
      legacyMirrorList = legacyMirrors.entries.map { it.key to it.value }
    }
  }

  fun removeMirror(source: String) {
    synchronized(legacyMirrors) {
      legacyMirrors.remove(source)
      legacyMirrorList = legacyMirrors.entries.map { it.key to it.value }
    }
  }

  fun clearMirrors() {
    synchronized(legacyMirrors) {
      legacyMirrors.clear()
      legacyMirrorList = emptyList()
    }
  }

  private fun mirrored(url: String): String {
    var result = url
    for ((from, to) in legacyMirrorList) {
      if (from.isNotEmpty() && result.startsWith(from)) result = result.replaceFirst(from.toRegex(), to)
    }
    return result
  }

  /**统一的重试外壳：只重试可恢复错误，Http 层穷尽路线后不再整轮重跑*/
  private suspend fun <T> withRetry(url: String, maxRetry: Int, block: suspend () -> T): T {
    for (attempt in 0..maxRetry) {
      currentCoroutineContext().ensureActive()

      try {
        return block()
      } catch (e: CancellationException) {
        throw e
      } catch (e: InterruptedException) {
        throw e
      } catch (e: Throwable) {
        // Http 层已经遍历完全部镜像候选（或状态码本身是永久错误）时，外层不再重试：
        // 否则 5 轮 × 12 条路线 = 60 次请求、每次最长 30s，代理下会卡死好几分钟。
        if (attempt >= maxRetry || e.isPermanentHttpError() || e.isExhausted()) throw e

        delay((RETRY_DELAY_MS*(attempt + 1)).milliseconds)
      }
    }

    throw IllegalStateException("download failed: $url")
  }

  private suspend fun <T> request(url: String, maxRetry: Int, handler: (Http.HttpResponse) -> T): T =
    withRetry(url, maxRetry) { getRequest(url, handler) }

  private fun Throwable.isPermanentHttpError(): Boolean =
    (this is Http.HttpStatusException && status.code in 400..499 &&
      status.code != 408 && status.code != 429) ||
      this is Http.AllRoutesFailedException

  /**Http 层已遍历完全部候选路线的 HTTP 错误，外层不再重跑整轮*/
  private fun Throwable.isExhausted(): Boolean =
    this is Http.HttpStatusException && exhaustedRoutes

  private suspend fun <T> getRequest(url: String, handler: (Http.HttpResponse) -> T): T = withContext(Dispatchers.IO) {
    var result: T? = null
    var failure: Throwable? = null

    val realUrl = mirrored(url)
    Http.get(realUrl).error { failure = it }.block { result = handler(it) }

    failure?.let { throw it }

    result ?: throw IllegalStateException("request returned no response: $url")
  }

  private fun copyBody(res: Http.HttpResponse, out: OutputStream, progressBack: Cons<Float>?, job: Job?) {
    // 2xx 却没有响应流说明连接被代理/对端中断；不能当成功静默返回，否则会落一个空文件
    val input = res.getResultAsStream() ?: throw java.io.IOException("empty response body (status ${res.status.code})")
    val total = res.contentLength
    val buffer = ByteArray(BUFFER_SIZE)

    var curr = 0L
    while (true) {
      job?.ensureActive()
      if (Thread.currentThread().isInterrupted) throw InterruptedException()

      val read = input.read(buffer)
      if (read == -1) break

      out.write(buffer, 0, read)
      curr += read
      if (total > 0) progressBack?.get(curr.toFloat()/total)
    }

    // Content-Length 已知时，字节数对不上说明连接被中途掐断；抛错让上层重试，
    // 不要把一个残缺文件当成功交出去。
    if (total > 0 && curr != total) {
      throw java.io.IOException("download truncated: $curr/$total bytes")
    }
  }

  private fun launchDownload(
    errHandler: Cons<Throwable>?,
    block: suspend CoroutineScope.() -> Unit
  ): Job = scope.launch {
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      if (debugInfo) Log.err(e)
      errHandler?.get(e)
    }
  }

  suspend fun downloadToStream(
    url: String,
    stream: OutputStream,
    progressBack: Cons<Float>? = null,
    maxRetry: Int = MAX_RETRY,
  ) {
    val job = currentCoroutineContext()[Job]

    stream.use { out ->
      // 流式接口无法回滚已经写出的字节；重试会把第二遍内容追加到后面。
      // 这里只尝试一次，避免生成重复/损坏的数据（maxRetry 保留为兼容签名）。
      request(url, 0) { res ->
        copyBody(res, out, progressBack, job)
      }
    }
  }

  suspend fun getString(
    url: String,
    maxRetry: Int = MAX_RETRY,
  ): String = request(url, maxRetry) { it.getResultAsString() }

  suspend fun downloadToFile(
    url: String,
    file: Fi,
    progressBack: Cons<Float>? = null,
    maxRetry: Int = MAX_RETRY,
  ) {
    val job = currentCoroutineContext()[Job]

    // 每次重试都重新截断并打开文件：直接复用同一个流的话，
    // 中途失败后重试会把第二遍字节追加到残缺内容后面，得到损坏的文件。
    withRetry(url, maxRetry) {
      getRequest(url) { res ->
        file.write(false).use { out -> copyBody(res, out, progressBack, job) }
      }
    }
  }

  suspend fun downloadImg(
    url: String,
    errDef: TextureRegion,
    progressBack: Cons<Float>? = null,
    maxRetry: Int = MAX_RETRY,
    completed: Cons<TextureRegion>? = null,
  ): TextureRegion {
    val result = TextureRegion(errDef)

    downloadInto(url, result, progressBack, maxRetry, completed)

    return result
  }

  private suspend fun downloadInto(
    url: String,
    result: TextureRegion,
    progressBack: Cons<Float>?,
    maxRetry: Int,
    completed: Cons<TextureRegion>?,
  ) {
    val job = currentCoroutineContext()[Job]

    val bytes = request(url, maxRetry) { res ->
      val out = OptimizedByteArrayOutputStream(max(0, res.contentLength).toInt())

      out.use { copyBody(res, it, progressBack, job) }

      out.toByteArray()
    }

    val pix = Pixmap(bytes)

    withContext(Dispatchers.Post) {
      try {
        val tex = Texture(pix)
        tex.setFilter(Texture.TextureFilter.linear)
        result.set(tex)

        completed?.get(result)
      } finally {
        pix.dispose()
      }
    }
  }

  fun launchDownloadToStream(
    url: String,
    stream: OutputStream,
    progressBack: Cons<Float>? = null,
    errHandler: Cons<Throwable>? = null,
    completed: Runnable? = null,
  ): Job = launchDownload(errHandler) {
    downloadToStream(url, stream, progressBack)
    completed?.run()
  }

  fun launchDownloadToFile(
    url: String,
    file: Fi,
    progressBack: Cons<Float>? = null,
    errHandler: Cons<Throwable>? = null,
    completed: Runnable? = null,
  ): Job = launchDownload(errHandler) {
    downloadToFile(url, file, progressBack)
    completed?.run()
  }

  fun launchDownloadImg(
    url: String,
    errDef: TextureRegion,
    progressBack: Cons<Float>? = null,
    errHandler: Cons<Throwable>? = null,
    completed: Cons<TextureRegion>? = null,
  ): TextureRegion {
    val result = TextureRegion(errDef)

    startImgDownload(url, result, progressBack, errHandler, completed)

    return result
  }

  private fun startImgDownload(
    url: String,
    result: TextureRegion,
    progressBack: Cons<Float>?,
    errHandler: Cons<Throwable>?,
    completed: Cons<TextureRegion>?,
  ): Job = launchDownload(errHandler) {
    downloadInto(url, result, progressBack, MAX_RETRY, completed)
  }

  fun downloadLazyImg(
    url: String,
    errDef: TextureRegion,
    progressBack: Cons<Float>? = null,
    errHandler: Cons<Throwable>? = null,
    completed: Cons<TextureRegion>? = null,
  ): LazyRegionProv {
    val result = TextureRegion(errDef)

    return LazyRegionProv(result) {
      startImgDownload(url, result, progressBack, errHandler, completed)
    }
  }

  fun downloadLazyDrawable(
    url: String,
    errDef: TextureRegion,
    progressBack: Cons<Float>? = null,
    errHandler: Cons<Throwable>? = null,
    completed: Cons<TextureRegion>? = null,
  ): Drawable {
    val prov = downloadLazyImg(url, errDef, progressBack, errHandler, completed)

    return object: TextureRegionDrawable(prov.region){
      override fun draw(x: Float, y: Float, width: Float, height: Float) {
        prov.init()
        super.draw(x, y, width, height)
      }
    }
  }
}

data class LazyRegionProv(
  val region: TextureRegion,
  val downloader: () -> Job,
) {
  private var job: Job? = null

  val started: Boolean get() = job != null

  fun init() {
    if (job != null) return

    job = downloader()
  }

  fun cancel() {
    job?.cancel()
  }
}
