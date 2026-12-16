package helium.net

import arc.Core
import arc.func.Cons
import arc.func.ConsT
import arc.util.Log
import mindustry.Vars
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 自实现的 HTTP 传输层，替代 `arc.util.Http`。
 *
 * 为什么不用 Arc 的：
 *   1) Arc 的默认超时是 connect/read 各 8 秒写死——开着代理时一次 TLS 握手 + 转发
 *      + 响应经常超过 8 秒，直接进重试并耗尽；这里 connect 5s、read 30s 分开设。
 *   2) Arc 不设 `Accept-Encoding: identity`；代理加了 gzip 后 `Content-Length` 与
 *      实际字节数对不上，进度算出负数，还掩盖截断。
 *   3) Arc 不设 User-Agent / Accept；GitHub API 缺 UA 会被 403。
 *   4) Arc 没有镜像级联。GitHub 未登录配额仅 60 次/小时，API 请求走第三方
 *      gh-proxy 镜像可以从镜像自身出口访问，不受本机配额限制——这正是 Neon 的
 *      下载器（MdtRecommendation）能在同样网络下正常工作的关键差异。
 *
 * 设计约束：
 *   - API 形状与 arc.util.Http 兼容（Http.get / Http.request / HttpRequest 链式 /
 *     HttpResponse / HttpStatus / HttpStatusException），调用方只改 import。
 *   - 含 `Authorization` 的请求、非 GET 请求、带请求体的请求一律**只直连**，
 *     绝不经过第三方公共镜像（避免泄漏 token，也避免 POST 被镜像改写）。
 *   - 无鉴权 GET 且目标为 GitHub 域名时：直连优先，失败（连接错误 / 403 限流 /
 *     429 / 5xx）再按顺序走 gh-proxy 镜像，每个镜像失败换下一个。
 *   - 直连若因系统代理失败，会再尝试一次 `Proxy.NO_PROXY`（TUN 模式下仍由 VPN 接管）。
 *   - 镜像返回 `text/html`（代理错误页）视为失败并换路；回调自己抛的异常不再换路。
 *   - 静态缓存只对「无鉴权 GET 的 GitHub 非 API 资源」生效，且排除 .json。
 */
object Http {

  enum class HttpMethod { GET, POST, PUT, DELETE, HEAD, CONNECT, OPTIONS, TRACE }

  class HttpStatus(val code: Int) {
    override fun equals(other: Any?): Boolean = other is HttpStatus && other.code == code
    override fun hashCode(): Int = code
    override fun toString(): String = code.toString()

    companion object {
      val UNKNOWN_STATUS = HttpStatus(-1)
      val OK = HttpStatus(200)
      val CREATED = HttpStatus(201)
      val ACCEPTED = HttpStatus(202)
      val NO_CONTENT = HttpStatus(204)
      val MOVED_PERMANENTLY = HttpStatus(301)
      val FOUND = HttpStatus(302)
      val NOT_MODIFIED = HttpStatus(304)
      val BAD_REQUEST = HttpStatus(400)
      val UNAUTHORIZED = HttpStatus(401)
      val FORBIDDEN = HttpStatus(403)
      val NOT_FOUND = HttpStatus(404)
      val METHOD_NOT_ALLOWED = HttpStatus(405)
      val REQUEST_TIMEOUT = HttpStatus(408)
      val CONFLICT = HttpStatus(409)
      val GONE = HttpStatus(410)
      val UNPROCESSABLE_ENTITY = HttpStatus(422)
      val TOO_MANY_REQUESTS = HttpStatus(429)
      val INTERNAL_SERVER_ERROR = HttpStatus(500)
      val BAD_GATEWAY = HttpStatus(502)
      val SERVICE_UNAVAILABLE = HttpStatus(503)
      val GATEWAY_TIMEOUT = HttpStatus(504)

      private val cache = HashMap<Int, HttpStatus>()

      @Synchronized
      fun byCode(code: Int): HttpStatus =
        cache.getOrPut(code) { HttpStatus(code) }
    }
  }

  class HttpStatusException(
    message: String,
    val status: HttpStatus,
    val response: HttpResponse,
  ) : RuntimeException(message) {
    /**该请求已在本层遍历完全部镜像候选，外层不应再整轮重试*/
    var exhaustedRoutes: Boolean = false
      internal set
  }

  /**Could not reach any route (直连+镜像全失败)。外层不应再整轮重试*/
  class AllRoutesFailedException(message: String, cause: Throwable?) : java.io.IOException(message, cause)

  class HttpResponse internal constructor(
    internal val connection: HttpURLConnection?,
    val status: HttpStatus,
    private var cached: ByteArray? = null,
  ) {
    val contentLength: Long
      get() = cached?.size?.toLong() ?: try {
        connection?.contentLength?.toLong()?.takeIf { it >= 0 } ?: 0L
      } catch (_: Throwable) {
        0L
      }

    val contentType: String?
      get() = try { connection?.contentType } catch (_: Throwable) { null }

    fun getResultAsStream(): InputStream? {
      cached?.let { return ByteArrayInputStream(it) }
      return try {
        val c = connection ?: return null
        if (status.code in 200..299) c.inputStream else c.errorStream
      } catch (_: Throwable) {
        null
      }
    }

    /**把响应读完并缓存，保证同一响应被读取多次时不会第二次拿到空内容*/
    private fun readAll(): ByteArray {
      cached?.let { return it }
      val bytes = try {
        getResultAsStream()?.use { it.readBytes() } ?: ByteArray(0)
      } catch (_: Throwable) {
        ByteArray(0)
      }
      cached = bytes
      return bytes
    }

    fun getResultAsString(): String = String(readAll(), Charsets.UTF_8)

    fun getResult(): ByteArray = readAll()

    fun getHeader(name: String): String? = try {
      connection?.getHeaderField(name)
    } catch (_: Throwable) {
      null
    }

    companion object {
      /**用内存字节构造响应，脱离底层连接（静态缓存命中用）*/
      fun ofBytes(code: Int, bytes: ByteArray): HttpResponse =
        HttpResponse(null, HttpStatus.byCode(code), bytes)
    }
  }

  private const val DEFAULT_UA = "Helium-Mindustry-Mod"
  private const val DEFAULT_CONNECT_TIMEOUT = 5000

  /**
   * 读取超时对齐 MindustryX 的自动更新：它显式 timeout(30000)，
   * 而 Arc Http 默认只有 8 秒。开着代理时一次 TLS 握手 + 代理转发 + GitHub 响应
   * 很容易超过 8 秒；15 秒在慢链路上仍可能不够，统一用 30 秒。
   */
  private const val DEFAULT_READ_TIMEOUT = 30000

  /** 静态资源缓存（GitHub 非 API GET），对齐 MDTX 的 githubAcceleration.cache */
  private const val CACHE_TTL_MS = 120L * 60L * 1000L
  private const val MAX_CACHE_BYTES = 2 * 1024 * 1024
  private const val MAX_CACHE_TOTAL_BYTES = 64L * 1024 * 1024

  /**
   * GitHub 镜像池（两方案合并）。
   *
   * 前两项来自 MindustryX 的默认池：
   *   gh.tinylake.top  支持 API + 资源下载
   *   ghproxy.com      仅资源下载
   * 后面接 Neon 实测可用的池（gh-proxy.com / github.chenc.dev 支持 API，其余仅资源）。
   * API 请求只会发到 apiEnabled=true 的镜像，否则会拿到 HTML 404。
   */
  /**把字符串解析成 URL。用 URI.toURL() 兼容新版本 JDK，同时把语法错误转成 IOException。*/
  private fun parseUrl(target: String): URL = try {
    URI(target).toURL()
  } catch (e: java.net.URISyntaxException) {
    throw IOException("invalid url: $target", e)
  }

  private data class Mirror(val url: String, val apiEnabled: Boolean, val builtin: Boolean = true)

  enum class MirrorAddResult { OK, INVALID, EXISTS }

  private val BUILTIN_MIRRORS = listOf(
    Mirror("https://gh.tinylake.top", apiEnabled = true),
    Mirror("https://ghproxy.com", apiEnabled = false),
    Mirror("https://gh-proxy.com", apiEnabled = true),
    Mirror("https://github.chenc.dev", apiEnabled = true),
    Mirror("https://ghfast.top", apiEnabled = false),
    Mirror("https://gh.monlor.com", apiEnabled = false),
    Mirror("https://gh.dpik.top", apiEnabled = false),
    Mirror("https://ghpxy.hwinzniej.top", apiEnabled = false),
    Mirror("https://ghfile.geekertao.top", apiEnabled = false),
    Mirror("https://gh.llkk.cc", apiEnabled = false),
    Mirror("https://ghproxy.cc", apiEnabled = false),
  )

  // ===== 玩家自定义镜像与手动路由 =====
  private const val KEY_CUSTOM_MIRRORS = "helium-http-custom-mirrors"
  private const val KEY_ROUTE_AUTO = "helium-http-route-auto"
  private const val KEY_ROUTE_KEY = "helium-http-route-key"

  @Volatile private var customMirrorsCache: List<Mirror>? = null

  /**当前路由选择：null = 自动；"" = 直连；其他 = 指定镜像 base url*/
  fun routeSelection(): String? =
    if (Core.settings.getBool(KEY_ROUTE_AUTO, true)) null else Core.settings.getString(KEY_ROUTE_KEY, "")

  fun setRouteSelection(selection: String?) {
    if (selection == null) {
      Core.settings.put(KEY_ROUTE_AUTO, true)
    } else {
      Core.settings.put(KEY_ROUTE_AUTO, false)
      Core.settings.put(KEY_ROUTE_KEY, selection)
    }
  }

  private fun loadCustomMirrors(): List<Mirror> {
    val raw = Core.settings.getString(KEY_CUSTOM_MIRRORS, "")
    if (raw.isBlank()) return emptyList()
    return raw.split('\n').mapNotNull { line ->
      if (line.isBlank()) return@mapNotNull null
      val parts = line.split('\t')
      val url = parts.getOrNull(0)?.trim()?.trimEnd('/') ?: return@mapNotNull null
      if (url.isEmpty()) return@mapNotNull null
      Mirror(url, parts.getOrNull(1) != "0", builtin = false)
    }
  }

  private fun customMirrors(): List<Mirror> {
    customMirrorsCache?.let { return it }
    synchronized(this) {
      customMirrorsCache?.let { return it }
      return loadCustomMirrors().also { customMirrorsCache = it }
    }
  }

  private fun allMirrors(): List<Mirror> = BUILTIN_MIRRORS + customMirrors()

  private fun saveCustomMirrors(list: List<Mirror>) {
    customMirrorsCache = list
    Core.settings.put(KEY_CUSTOM_MIRRORS, list.joinToString("\n") { it.url + "\t" + if (it.apiEnabled) "1" else "0" })
  }

  private fun normalizeMirrorUrl(raw: String): String? {
    var url = raw.trim()
    if (url.isEmpty()) return null
    // 没写协议时按 https 处理；写了错误协议（如 hhyps://）仍会判无效。
    if (!url.contains("://")) url = "https://$url"
    url = url.trimEnd('/')
    return try {
      val uri = URI(url)
      val scheme = uri.scheme?.lowercase()
      if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) url else null
    } catch (_: Throwable) {
      null
    }
  }

  fun addCustomMirror(raw: String, apiEnabled: Boolean): MirrorAddResult {
    val url = normalizeMirrorUrl(raw) ?: return MirrorAddResult.INVALID
    if (allMirrors().any { it.url.equals(url, ignoreCase = true) }) return MirrorAddResult.EXISTS
    val list = customMirrors().toMutableList()
    list.add(Mirror(url, apiEnabled, builtin = false))
    saveCustomMirrors(list)
    mirrorLatency.remove(url)
    probeAt = 0L
    return MirrorAddResult.OK
  }

  fun removeCustomMirror(url: String) {
    val list = customMirrors().filterNot { it.url == url }
    if (list.size == customMirrors().size) return
    saveCustomMirrors(list)
    if (routeSelection() == url) setRouteSelection(null)
    mirrorLatency.remove(url)
    probeAt = 0L
  }

  /**非 API 资源（raw.githubusercontent / release 下载等）用全部镜像；API 只用支持 API 的*/
  private fun mirrorsFor(url: String): List<String> {
    val api = url.lowercase().startsWith("https://api.github.com/")
    return allMirrors().filter { !api || it.apiEnabled }.map { it.url }
  }

  // ===== 镜像延迟探测：并行测速后按延迟排序 =====
  //
  // 目标：不再固定按列表顺序碰运气，而是先并发探一遍每个镜像的响应延迟，
  // 取「首字节时间」排序，最快者优先。结果缓存 10 分钟，避免每个请求都测。
  //
  // 探针 URL 用最轻量的静态资源（icon.png），不碰 GitHub API（避免消耗 60 次/小时配额）。
  private const val PROBE_TIMEOUT_MS = 4000
  private const val PROBE_TTL_MS = 10L * 60L * 1000L
  private const val CONTINUOUS_PROBE_INTERVAL_MS = 30_000L
  private const val PROBE_FAIL_COOLDOWN_MS = 30_000L
  // 用 Anuken/Mindustry 官方仓库的 README 当探针：路径长期稳定、体积小、不耗 GitHub API 配额
  private const val PROBE_URL = "https://raw.githubusercontent.com/Anuken/Mindustry/master/README.md"

  /**镜像 → 测得的首字节耗时（毫秒）*/
  private val mirrorLatency = java.util.concurrent.ConcurrentHashMap<String, Long>()

  /**直连延迟的伪 key（与镜像同表参与排序）*/
  private const val DIRECT_KEY = ""
  @Volatile private var probeAt = 0L

  // ===== 界面活动期间的持续测速 =====
  private val probeListeners = CopyOnWriteArrayList<Runnable>()
  private val monitorOwners = CopyOnWriteArraySet<Any>()
  private val monitorLock = Any()
  private val probeLock = Any()
  private val probeExecutor: ExecutorService = Executors.newFixedThreadPool(6) { r ->
    Thread(r, "helium-probe").apply { isDaemon = true }
  }
  private val probeOrchestrator: ExecutorService = Executors.newSingleThreadExecutor { r ->
    Thread(r, "helium-probe-orch").apply { isDaemon = true }
  }
  private var monitorScheduler: ScheduledExecutorService? = null
  private var monitorFuture: ScheduledFuture<*>? = null

  fun addProbeListener(listener: Runnable) {
    if (!probeListeners.contains(listener)) probeListeners.add(listener)
  }

  fun removeProbeListener(listener: Runnable) {
    probeListeners.remove(listener)
  }

  /**在模组界面或网络界面显示期间登记持续测速；离开时调用 unwatchLatency*/
  fun watchLatency(owner: Any) {
    synchronized(monitorLock) {
      if (!monitorOwners.add(owner)) return
      if (monitorFuture != null && !monitorFuture!!.isCancelled) return
      val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "helium-http-watch").apply { isDaemon = true }
      }
      monitorScheduler = scheduler
      monitorFuture = scheduler.scheduleWithFixedDelay({
        runCatching { probeMirrors(force = true) }
      }, CONTINUOUS_PROBE_INTERVAL_MS, CONTINUOUS_PROBE_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }
  }

  fun unwatchLatency(owner: Any) {
    synchronized(monitorLock) {
      if (!monitorOwners.remove(owner)) return
      if (monitorOwners.isEmpty()) {
        monitorFuture?.cancel(false)
        monitorFuture = null
        monitorScheduler?.shutdown()
        monitorScheduler = null
      }
    }
  }

  private fun notifyProbeListeners() {
    if (probeListeners.isEmpty()) return
    Core.app.post {
      probeListeners.forEach { runCatching { it.run() } }
    }
  }

  /**
   * 不阻塞地触发一次探测（若尚未探测或已过期）。
   * 探测在后台线程跑，当前请求仍按现有顺序走；测完后后续请求立刻用上最新排序。
   * 这样首次请求不会被测速拖慢，也不会重复并发探测。
   */
  private fun triggerProbe() {
    val now = System.currentTimeMillis()
    if (now - probeAt < PROBE_TTL_MS && mirrorLatency.isNotEmpty()) return
    // probeMirrors 自身串行化；多个并发触发只会有一个真正执行探测。
    probeOrchestrator.submit { runCatching { probeMirrors() } }
  }

  /**
   * 并行探测直连与全部镜像，刷新 [mirrorLatency]。
   * 用线程池并发，每个探针对 PROBE_URL 发一个 GET，只取响应头就断开（不耗 API 配额）。
   * 超时 4 秒；不可达记为 Long.MAX_VALUE。
   */
  fun probeMirrors(force: Boolean = false) {
    synchronized(probeLock) { probeMirrorsLocked(force) }
  }

  private fun probeMirrorsLocked(force: Boolean = false) {
    val now = System.currentTimeMillis()
    if (!force && now - probeAt < PROBE_TTL_MS && mirrorLatency.isNotEmpty()) return
    probeAt = now

    val probeBase = PROBE_URL
    try {
      val probeTargets = ArrayList<Pair<String, String>>(allMirrors().size + 1)
      // 直连也测：延迟低的路线优先，不再固定直连第一
      probeTargets.add(DIRECT_KEY to probeBase)
      for (mirror in allMirrors()) probeTargets.add(mirror.url to (mirror.url.trimEnd('/') + "/" + probeBase))

      val futures = probeTargets.map { (key, target) ->
        key to probeExecutor.submit<Long> {
          val start = System.nanoTime()
          var conn: HttpURLConnection? = null
          try {
            conn = (parseUrl(target).openConnection() as HttpURLConnection).apply {
              connectTimeout = PROBE_TIMEOUT_MS
              readTimeout = PROBE_TIMEOUT_MS
              requestMethod = "GET"
              setRequestProperty("User-Agent", DEFAULT_UA)
              setRequestProperty("Accept-Encoding", "identity")
              instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code in 200..399) {
              val type = conn.contentType ?: ""
              val head = ByteArray(256)
              val n = conn.inputStream.use { it.read(head) }
              val text = if (n > 0) String(head, 0, n, Charsets.UTF_8) else ""
              // 部分代理会用 200 + HTML 错误页伪装成功；这类响应不能记为可用路线。
              if (!type.contains("text/html", true) && n > 0 && !text.contains("<html", true)) {
                (System.nanoTime() - start) / 1_000_000L
              } else {
                Long.MAX_VALUE
              }
            } else {
              Long.MAX_VALUE
            }
          } catch (_: Throwable) {
            Long.MAX_VALUE
          } finally {
            runCatching { conn?.disconnect() }
          }
        }
      }
      var anyReachable = false
      futures.forEach { (key, future) ->
        // 超时或异常也必须写回不可达，不能保留上一次的旧延迟。
        val latency = runCatching { future.get(5, java.util.concurrent.TimeUnit.SECONDS) }
          .getOrElse { Long.MAX_VALUE }
        mirrorLatency[key] = latency
        if (latency != Long.MAX_VALUE) anyReachable = true
      }
      if (anyReachable) {
        val best = mirrorLatency.entries
          .filter { it.value != Long.MAX_VALUE }
          .minByOrNull { it.value }
        Log.info("[helium] 镜像测速: @ 条可用，最快 @ (@ms)", mirrorLatency.count { it.value != Long.MAX_VALUE },
          best?.key?.ifEmpty { "直连" } ?: "-", best?.value ?: -1)
      }
      // 一个都没通：不锁满 TTL，但留 30 秒冷却，避免离线时每个请求都狂发探测
      if (!anyReachable) probeAt = System.currentTimeMillis() - (PROBE_TTL_MS - PROBE_FAIL_COOLDOWN_MS)
    } catch (e: Throwable) {
      probeAt = System.currentTimeMillis() - (PROBE_TTL_MS - PROBE_FAIL_COOLDOWN_MS)
      Log.info("[helium] 镜像探测失败: @", e.toString())
    }
    notifyProbeListeners()
  }


  /**供网络状态面板展示的路线快照*/
  data class RouteInfo(
    val url: String,
    val isDirect: Boolean,
    val apiEnabled: Boolean,
    val tested: Boolean,
    val reachable: Boolean,
    val latencyMs: Long,
    val builtin: Boolean,
  )

  /**列出直连与全部镜像当前缓存的延迟，不触发新探测*/
  fun routeStatus(): List<RouteInfo> {
    fun info(key: String, url: String, direct: Boolean, api: Boolean, builtin: Boolean): RouteInfo {
      val v = mirrorLatency[key]
      return RouteInfo(
        url = url,
        isDirect = direct,
        apiEnabled = api,
        tested = v != null,
        reachable = v != null && v != Long.MAX_VALUE,
        latencyMs = if (v != null && v != Long.MAX_VALUE) v else -1L,
        builtin = builtin
      )
    }

    val out = ArrayList<RouteInfo>(allMirrors().size + 1)
    out.add(info(DIRECT_KEY, "https://github.com", true, true, true))
    for (m in allMirrors()) out.add(info(m.url, m.url, false, m.apiEnabled, m.builtin))
    return out
  }

  /**按当前手动/自动选择求一条实际路线；apiOnly=true 时只考虑支持 API 的镜像*/
  private fun activeRoute(apiOnly: Boolean): RouteInfo? {
    val statuses = routeStatus()
    val pool = statuses.filter { it.isDirect || !apiOnly || it.apiEnabled }
    val selection = routeSelection()
    if (selection != null) {
      val chosen = pool.firstOrNull {
        if (selection.isEmpty()) it.isDirect else it.url == selection
      }
      if (chosen != null) return chosen
    }
    return pool.filter { it.reachable }.minByOrNull { it.latencyMs }
      ?: pool.firstOrNull { it.isDirect }
      ?: pool.firstOrNull()
  }

  /**当前应显示在入口上的路线：手动选择优先，自动时取当前最快可达路线*/
  fun activeRouteStatus(): RouteInfo? = activeRoute(false)

  /**下载 API（releases/latest 等）实际会优先使用的路线*/
  fun activeDownloadRoute(): RouteInfo? = activeRoute(true)

  /**检测/模组清单（mods.json）实际会优先使用的路线*/
  fun activeDetectRoute(): RouteInfo? = activeRoute(false)

  /**后台强制重新探测一轮；完成后在主线程回调*/
  fun probeAsync(force: Boolean = true, onDone: Runnable? = null) {
    probeOrchestrator.submit {
      try {
        probeMirrors(force)
      } finally {
        if (onDone != null) runCatching { Core.app.post(onDone) }
      }
    }
  }

  // ===== 静态资源缓存（对齐 MDTX 的 githubAcceleration.cache）=====
  // 只缓存 GitHub 的非 API 资源 GET（mods.json、图标、release 资产小文件），
  // 不缓存 API 响应（配额/时效敏感），也不缓存带鉴权头的请求。
  // 目录：data/cache/helium-http，TTL 120 分钟，单文件上限 2 MiB。

  private val cacheRoot: arc.files.Fi? by lazy {
    runCatching {
      Vars.dataDirectory.child("cache").child("helium-http").also { it.mkdirs() }
    }.getOrNull()
  }

  private fun cacheKey(url: String): String =
    MessageDigest.getInstance("SHA-1").digest(url.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }

  private fun cacheFile(url: String): arc.files.Fi? =
    cacheRoot?.child(cacheKey(url) + ".bin")

  private fun readCache(url: String): ByteArray? {
    val file = cacheFile(url) ?: return null
    if (!file.exists()) return null
    if (System.currentTimeMillis() > file.lastModified() + CACHE_TTL_MS) {
      runCatching { file.delete() }
      return null
    }
    return runCatching { file.readBytes() }.getOrNull()
  }

  private fun writeCache(url: String, data: ByteArray) {
    if (data.isEmpty() || data.size > MAX_CACHE_BYTES) return
    runCatching { cacheFile(url)?.writeBytes(data) }
      .onFailure { Log.warn("[helium] HTTP 缓存写入失败: @", it.toString()) }
    trimCache()
  }

  /**缓存总量超过上限时，从最旧的文件开始删除*/
  private fun trimCache() {
    val root = cacheRoot ?: return
    runCatching {
      val files = root.list() ?: return@runCatching
      var total = files.sumOf { it.length() }
      if (total > MAX_CACHE_TOTAL_BYTES) {
        files.sortedBy { it.lastModified() }.forEach { f ->
          if (total > MAX_CACHE_TOTAL_BYTES) {
            val len = f.length()
            if (f.delete()) total -= len
          }
        }
      }
    }
  }

  /**
   * 可缓存判定：GitHub 非 API 的静态资源（图标、jar/zip 等）。
   * 显式排除 .json —— mods.json 是模组清单，用户点「刷新」必须拿到最新，
   * 若命中缓存会让刷新静默失效。
   */
  private fun isCacheable(url: String, method: HttpMethod, hasAuth: Boolean, hasBody: Boolean): Boolean {
    if (method != HttpMethod.GET || hasAuth || hasBody) return false
    val lower = url.lowercase()
    if (!isGithubUrl(url)) return false
    if (lower.startsWith("https://api.github.com/")) return false
    val path = lower.substringBefore('?')
    // 排除 json / hjson：清单与模组元数据都可能随仓库更新，缓存会让刷新/探测失效
    if (path.endsWith(".json") || path.endsWith(".hjson")) return false
    return true
  }

  fun clearCache() {
    runCatching { cacheRoot?.list()?.forEach { it.delete() } }
  }

  private val executor: ExecutorService = Executors.newFixedThreadPool(6) { r ->
    Thread(r, "helium-http").apply { isDaemon = true }
  }

  fun request(method: HttpMethod, url: String): HttpRequest = HttpRequest(method, url)
  fun get(url: String): HttpRequest = request(HttpMethod.GET, url)
  fun post(url: String): HttpRequest = request(HttpMethod.POST, url)
  fun post(url: String, content: String): HttpRequest = request(HttpMethod.POST, url).content(content)

  fun get(url: String, callback: ConsT<HttpResponse, Exception>) {
    get(url).submit(callback)
  }

  fun get(url: String, callback: ConsT<HttpResponse, Exception>, error: Cons<Throwable>) {
    get(url).error(error).submit(callback)
  }

  fun post(url: String, callback: ConsT<HttpResponse, Exception>) {
    post(url).submit(callback)
  }

  private fun isGithubUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.startsWith("https://api.github.com/") ||
      lower.startsWith("https://raw.githubusercontent.com/") ||
      lower.startsWith("https://github.com/") ||
      lower.startsWith("https://objects.githubusercontent.com/") ||
      lower.startsWith("https://codeload.github.com/")
  }

  class HttpRequest internal constructor(
    var method: HttpMethod,
    var url: String,
  ) {
    private val headers = LinkedHashMap<String, String>()
    private var connectTimeout = DEFAULT_CONNECT_TIMEOUT
    private var readTimeout = DEFAULT_READ_TIMEOUT
    private var followRedirects = true
    private var bodyText: String? = null
    private var bodyStream: InputStream? = null
    private var errorHandler: Cons<Throwable>? = null
    private var useMirrors = true

    fun error(handler: Cons<Throwable>): HttpRequest = apply { errorHandler = handler }
    fun header(name: String, value: String): HttpRequest = apply { headers[name] = value }
    fun method(method: HttpMethod): HttpRequest = apply { this.method = method }
    fun url(url: String): HttpRequest = apply { this.url = url }
    fun timeout(ms: Int): HttpRequest = apply { connectTimeout = ms; readTimeout = ms }
    fun redirects(enabled: Boolean): HttpRequest = apply { followRedirects = enabled }
    fun credentials(enabled: Boolean): HttpRequest = apply { /* 不维护 cookie */ }
    fun content(content: String): HttpRequest = apply { bodyText = content; bodyStream = null }
    fun content(stream: InputStream): HttpRequest = apply { bodyStream = stream; bodyText = null }

    /**关闭镜像级联（默认开启，仅对无鉴权 GitHub GET 生效）*/
    fun mirrors(enabled: Boolean): HttpRequest = apply { useMirrors = enabled }

    fun submit(callback: ConsT<HttpResponse, Exception>) {
      executor.submit {
        try {
          execute(callback)
        } catch (t: Throwable) {
          notifyError(t)
        }
      }
    }

    fun block(callback: ConsT<HttpResponse, Exception>) {
      execute(callback)
    }

    private fun hasHeader(name: String): Boolean =
      headers.keys.any { it.equals(name, ignoreCase = true) }

    private fun candidates(): List<String> {
      val canMirror = useMirrors &&
        method == HttpMethod.GET &&
        bodyText == null && bodyStream == null &&
        !hasHeader("Authorization") &&
        isGithubUrl(url)

      if (!canMirror) return listOf(url)

      val pool = mirrorsFor(url)

      // 没测过延迟：保持原来的「直连优先、镜像依列表顺序」
      val ordered = if (mirrorLatency.isEmpty()) {
        val list = ArrayList<String>(pool.size + 1)
        list.add(url)
        for (mirror in pool) list.add(mirror.trimEnd('/') + "/" + url)
        list
      } else {
        // 测过延迟：直连与镜像同场比，按延迟升序取最优（同延迟保持原顺序）
        val directLatency = mirrorLatency[DIRECT_KEY] ?: Long.MAX_VALUE
        data class Route(val target: String, val latency: Long, val order: Int)
        val routes = ArrayList<Route>(pool.size + 1)
        routes.add(Route(url, directLatency, 0))
        pool.forEachIndexed { i, mirror ->
          routes.add(Route(mirror.trimEnd('/') + "/" + url, mirrorLatency[mirror] ?: Long.MAX_VALUE, i + 1))
        }
        routes.sortedWith(compareBy({ it.latency }, { it.order })).map { it.target }
      }

      // 手动选择：把选中的路线放到最前，其余路线保留作为失败回退
      val selection = routeSelection() ?: return ordered
      val preferred = if (selection.isEmpty()) {
        url
      } else {
        val api = url.lowercase().startsWith("https://api.github.com/")
        allMirrors().firstOrNull { it.url == selection && (!api || it.apiEnabled) }
          ?.let { it.url.trimEnd('/') + "/" + url }
      }
      if (preferred == null) return ordered
      val list = ordered.toMutableList()
      if (list.remove(preferred)) list.add(0, preferred)
      return list
    }

    private fun openConnection(target: String, proxy: Proxy?): HttpURLConnection {
      val url = parseUrl(target)
      val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection()) as HttpURLConnection

      conn.connectTimeout = connectTimeout
      conn.readTimeout = readTimeout
      conn.instanceFollowRedirects = followRedirects
      conn.requestMethod = method.name

      if (!hasHeader("User-Agent")) conn.setRequestProperty("User-Agent", DEFAULT_UA)
      if (!hasHeader("Accept")) conn.setRequestProperty("Accept", "application/octet-stream, application/json, */*")
      if (!hasHeader("Accept-Encoding")) conn.setRequestProperty("Accept-Encoding", "identity")
      headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }

      val text = bodyText
      val stream = bodyStream
      if (text != null || stream != null) {
        conn.doOutput = true
        if (text != null) {
          OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(text) }
        } else if (stream != null) {
          conn.outputStream.use { out -> stream.copyTo(out) }
        }
      }
      return conn
    }

    /**
     * 先用系统默认路由（会走系统代理/ProxySelector），连接失败再绕过系统代理试一次。
     * 仅在无请求体时允许重试：带 body 的请求若重发，流已被消费，重复提交会出错。
     */
    private fun openWithProxyFallback(target: String): HttpURLConnection {
      val hasBody = bodyText != null || bodyStream != null
      try {
        val conn = openConnection(target, null)
        try {
          conn.responseCode
          return conn
        } catch (e: IOException) {
          runCatching { conn.disconnect() }
          throw e
        }
      } catch (e: IOException) {
        if (hasBody) throw e
        Log.info("[helium] HTTP @ failed via system route, retrying with Proxy.NO_PROXY", target)
        return openConnection(target, Proxy.NO_PROXY).also { it.responseCode }
      }
    }

    private fun execute(callback: ConsT<HttpResponse, Exception>) {
      // 触发（不阻塞）一次并行测速；首次请求按原顺序走，测完后 10 分钟内按延迟排序
      if (useMirrors && isGithubUrl(url)) runCatching { triggerProbe() }

      // 缓存只对无鉴权 GET 生效：POST 登录/token、带 Authorization 的请求既不能命中也不能写入
      val cacheable = isCacheable(url, method, hasHeader("Authorization"), bodyText != null || bodyStream != null)
      if (cacheable) {
        readCache(url)?.let { bytes ->
          try {
            callback.get(HttpResponse.ofBytes(200, bytes))
            return
          } catch (t: Throwable) {
            notifyError(t)
            return
          }
        }
      }

      val routes = candidates()

      var lastError: Throwable? = null

      for ((index, target) in routes.withIndex()) {
        // 注意：按延迟排序后直连未必在第一位，判定必须比较原始 url
        val isDirect = target == url
        var conn: HttpURLConnection? = null
        try {
          conn = openWithProxyFallback(target)
          val status = HttpStatus.byCode(conn.responseCode)
          val response = HttpResponse(conn, status)

          if (status.code in 200..299) {
            // 镜像可能用 200 返回 HTML 错误页，不能当成功
            if (!isDirect) {
              val type = response.contentType ?: ""
              if (type.contains("text/html", ignoreCase = true)) {
                lastError = IOException("mirror returned HTML page: $target")
                conn.disconnect()
                continue
              }
            }

            // 静态资源：大小已知且不太大时读进内存，写缓存并用字节响应回给调用方
            var delivered: HttpResponse = response
            if (cacheable) {
              val len = response.contentLength
              if (len in 1..MAX_CACHE_BYTES.toLong()) {
                val bytes = try {
                  response.getResult()
                } catch (_: Throwable) {
                  ByteArray(0)
                }
                if (bytes.isNotEmpty()) {
                  writeCache(url, bytes)
                  delivered = HttpResponse.ofBytes(status.code, bytes)
                  runCatching { conn?.disconnect() }
                }
              }
            }

            try {
              callback.get(delivered)
            } catch (t: Throwable) {
              // 回调自己抛的业务异常（如 "not found"）交给 errorHandler，不换路重试
              notifyError(t)
            } finally {
              // 回调已在同步执行期间读完内容；此时释放底层连接，避免连接泄漏
              runCatching { conn?.disconnect() }
            }
            return
          }

          // 非 2xx：镜像一律换下一个；直连只在限流/服务端错误时换镜像
          // 镜像非 2xx 一律换；直连在 403/408/429/5xx 时换镜像（配额/服务端问题），
          // 其余 4xx 属请求本身的问题，原样返回不浪费镜像
          val retriable = !isDirect || status.code == 403 || status.code == 429 ||
            status.code == 408 || status.code in 500..599
          if (retriable && index < routes.size - 1) {
            lastError = HttpStatusException(
              "HTTP request failed with error: ${status.code}, URL = $target", status, response
            )
            runCatching { conn.disconnect() }
            continue
          }

          // 最终失败，按 Arc 语义交给 errorHandler。
          // errorHandler 里（如 GithubAPI.asGithubJson）会读错误响应体，所以先交付再断开。
          val statusError = HttpStatusException(
            "HTTP request failed with error: ${status.code}, URL = $target", status, response
          )
          statusError.exhaustedRoutes = routes.size > 1
          try {
            notifyError(statusError)
          } finally {
            runCatching { conn.disconnect() }
          }
          return
        } catch (t: Throwable) {
          lastError = t
          runCatching { conn?.disconnect() }
          // 网络错误：继续下一个候选（直连 → 镜像）
        }
      }

      if (routes.size > 1) {
        notifyError(
          AllRoutesFailedException("本次请求已尝试全部 ${routes.size} 条路线仍然失败: $url", lastError)
        )
      } else {
        notifyError(lastError ?: IOException("request failed: $url"))
      }
    }

    private fun notifyError(error: Throwable) {
      val handler = errorHandler
      if (handler == null) {
        Log.err("[helium] HTTP error: @", error.toString())
        return
      }
      try {
        handler.get(error)
      } catch (t: Throwable) {
        Log.err("[helium] HTTP error handler failed")
        Log.err(t)
      }
    }
  }
}
