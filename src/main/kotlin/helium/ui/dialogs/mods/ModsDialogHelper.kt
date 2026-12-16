package helium.ui.dialogs.mods

import arc.Core
import arc.files.Fi
import arc.func.Cons
import arc.func.Func
import arc.graphics.Color
import arc.graphics.g2d.Draw
import arc.math.Mathf
import arc.scene.Element
import arc.scene.style.Drawable
import arc.scene.style.TextureRegionDrawable
import arc.scene.ui.Button
import arc.scene.ui.layout.Cell
import arc.scene.ui.layout.Scl
import arc.scene.ui.layout.Table
import arc.struct.OrderedMap
import arc.struct.Seq
import arc.util.Align
import arc.util.Log
import arc.util.Scaling
import arc.util.Strings
import arc.util.Time
import arc.util.serialization.Jval
import helium.He
import helium.set
import helium.ui.ButtonEntry
import helium.ui.HeAssets
import helium.ui.UIUtils
import helium.util.Post
import helium.util.CLIENT_ONLY
import helium.util.DEPRECATED
import helium.util.Downloader
import helium.util.JAR_MOD
import helium.util.JS_MOD
import helium.util.ModStat
import helium.util.UNSUPPORTED
import helium.util.VersionCompareHelper.compareReleaseVersion
import helium.util.toStoreSize
import mindustry.Vars
import mindustry.core.Version
import mindustry.ctype.UnlockableContent
import mindustry.gen.Icon
import mindustry.gen.Tex
import mindustry.graphics.Pal
import mindustry.io.JsonIO
import mindustry.mod.Mods
import mindustry.ui.Bar
import mindustry.ui.Styles
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

object ModsDialogHelper {
  private val listScope = CoroutineScope(
    SupervisorJob()
    + Dispatchers.IO
    + CoroutineName("helium-mod-list")
  )

  private val listLock = Any()
  private var listDeferred: Deferred<OrderedMap<Name, ModListing>>? = null

  @Volatile
  var modList: OrderedMap<Name, ModListing>? = null
    private set

  val switchBut: Button.ButtonStyle = Button.ButtonStyle().also {
    it.up = Styles.none
    it.over = HeAssets.grayUIAlpha
    it.down = HeAssets.grayUI
    it.checked = HeAssets.grayUI
  }

  fun buildDescSelector(
    details: Table,
    get: () -> Int,
    set: (Int) -> Unit,
    contents: List<UnlockableContent>,
  ) {
    details.table { switch ->
      switch.left().defaults().center()
      switch.button({ it.add(Core.bundle["dialog.mods.description"], 0.85f) }, switchBut) { set(0) }
        .margin(12f).checked { get() == 0 }.disabled { t -> t.isChecked }
      switch.button({ it.add(Core.bundle["dialog.mods.rawText"], 0.85f) }, switchBut) { set(1) }
        .margin(12f).checked { get() == 1 }.disabled { t -> t.isChecked }
      if (contents.any()) {
        switch.button({ it.add(Core.bundle["dialog.mods.contents"], 0.85f) }, switchBut) { set(2) }
          .margin(12f).checked { get() == 2 }.disabled { t -> t.isChecked }
      }
    }.grow().padBottom(0f)
  }

  fun buildErrorIcons(status: Table, stat: Int) {
    ModStat.apply {
      if (stat.isLibMissing()) status.image(Icon.layersSmall).scaling(Scaling.fit).color(Color.crimson)
        .addTip(Core.bundle["dialog.mods.libMissing"])
      else if (stat.isLibIncomplete()) status.image(Icon.warningSmall).scaling(Scaling.fit)
        .color(Color.crimson)
        .addTip(Core.bundle["dialog.mods.libIncomplete"])
      else if (stat.isLibCircleDepending()) status.image(Icon.refresh).scaling(Scaling.fit)
        .color(Color.crimson)
        .addTip(Core.bundle["dialog.mods.libCircleDepending"])

      if (stat.isError()) status.image(Icon.cancelSmall).scaling(Scaling.fit).color(Color.crimson)
        .addTip(Core.bundle["dialog.mods.error"])
      if (stat.isBlackListed()) status.image(Icon.infoCircle).scaling(Scaling.fit).color(Color.crimson)
        .addTip(Core.bundle["dialog.mods.blackListed"])
    }
  }

  fun buildLinkButton(link: Table, modName: Name) {
    link.left().image(Icon.githubSmall).scaling(Scaling.fit).size(24f).color(Color.lightGray)
    val linkButton = link.button("...", Styles.nonet) {}
      .padLeft(4f).padRight(50f).wrap(true)
      .growX().left().align(Align.left).height(30f).disabled(true).get()

    linkButton.label.setAlignment(Align.left)
    linkButton.label.setFontScale(0.9f)

    getModList(
      errHandler = {
        linkButton.isDisabled = true
        linkButton.setText(Core.bundle["dialog.mods.checkFailed"])
      }
    ) { modList ->

      val modInfo = modList[modName]

      if (modInfo == null) {
        linkButton.isDisabled = true
        linkButton.setText(Core.bundle["dialog.mods.noGithubRepo"])
      }
      else {
        val url = "https://github.com/${modInfo.repo}"
        linkButton.isDisabled = false
        linkButton.setText(url)
        linkButton.clicked { Core.app.openURI(url) }
      }
    }
  }

  fun buildModAttrIcons(status: Table, stat: Int) {
    ModStat.apply {
      if (stat.isJAR()) status.image(HeAssets.java).scaling(Scaling.fit).color(Pal.reactorPurple)
        .addTip(Core.bundle["dialog.mods.jarMod"])
      if (stat.isJS()) status.image(HeAssets.javascript).scaling(Scaling.fit).color(Pal.accent)
        .addTip(Core.bundle["dialog.mods.jsMod"])
      if (!stat.isClientOnly()) status.image(Icon.hostSmall).scaling(Scaling.fit).color(Pal.techBlue)
        .addTip(Core.bundle["dialog.mods.hostMod"])

      if (stat.isDeprecated()) status.image(Icon.warningSmall).scaling(Scaling.fit).color(Color.crimson)
        .addTip(
          Core.bundle.format(
            "dialog.mods.deprecated",
            if (stat.isJAR()) Vars.minJavaModGameVersion else Vars.minModGameVersion
          )
        )
      else if (stat.isUnsupported()) status.image(Icon.warningSmall).scaling(Scaling.fit).color(Color.crimson)
        .addTip(Core.bundle["dialog.mods.unsupported"])
    }
  }

  fun buildModBasicStatus(status: Table, stat: Int) {
    buildModBasicStatus(status, stat, null)
  }

  fun buildModBasicStatus(status: Table, stat: Int, extra: (Table.() -> Unit)?) {
    ModStat.apply {
      val valid = stat.isValid()
      val enabled = stat.isEnabled()
      val icon = if (valid && enabled) Icon.okSmall else Icon.cancelSmall
      val color = if (valid && enabled) Pal.heal else Color.crimson
      val text = when {
        valid && !enabled -> Core.bundle["dialog.mods.modDisabled"]
        valid -> Core.bundle["dialog.mods.modStatCorrect"]
        else -> Core.bundle["dialog.mods.modStatError"]
      }

      status.image(icon).scaling(Scaling.fit).color(color).size(26f).pad(4f)
      val label = status.add(text, 0.85f).color(color)
      if (extra != null) label.growX()
      extra?.invoke(status)
      status.row()
    }
  }

  fun buildModAttrList(status: Table, stat: Int) {
    ModStat.apply {
      if (stat.isJAR()) {
        buildStatus(status, HeAssets.java, Core.bundle["dialog.mods.jarMod"], Pal.reactorPurple)
      }
      if (stat.isJS()) {
        buildStatus(status, HeAssets.javascript, Core.bundle["dialog.mods.jsMod"], Pal.accent)
      }
      if (!stat.isClientOnly()) {
        buildStatus(status, Icon.hostSmall, Core.bundle["dialog.mods.hostMod"], Pal.techBlue)
      }
    }
  }

  fun buildModErrList(status: Table, stat: Int) {
    ModStat.apply {
      if (stat.isDeprecated()) {
        buildStatus(
          status,
          Icon.warningSmall,
          Core.bundle.format(
            "dialog.mods.deprecated",
            if (stat.isJAR()) Vars.minJavaModGameVersion else Vars.minModGameVersion
          ),
          Color.crimson
        )
      }
      else if (stat.isUnsupported()) {
        buildStatus(status, Icon.warningSmall, Core.bundle["dialog.mods.unsupported"], Color.crimson)
      }

      if (stat.isLibMissing()) {
        buildStatus(status, Icon.layersSmall, Core.bundle["dialog.mods.libMissing"], Color.crimson)
      }
      else if (stat.isLibIncomplete()) {
        buildStatus(status, Icon.warningSmall, Core.bundle["dialog.mods.libIncomplete"], Color.crimson)
      }
      else if (stat.isLibCircleDepending()) {
        buildStatus(status, Icon.rotateSmall, Core.bundle["dialog.mods.libCircleDepending"], Color.crimson)
      }

      if (stat.isError()) {
        buildStatus(status, Icon.cancelSmall, Core.bundle["dialog.mods.error"], Color.crimson)
      }
      if (stat.isBlackListed()) {
        buildStatus(status, Icon.infoCircleSmall, Core.bundle["dialog.mods.blackListed"], Color.crimson)
      }
    }
  }

  fun buildStars(stars: Table, modInfo: ModListing) {
    stars.add(object : Element() {
      override fun draw() {
        validate()
        Draw.color(Color.darkGray)
        Icon.starSmall.draw(
          x - width*0.2f, y - height*0.2f,
          0f, 0f, width, height,
          1.4f, 1.4f, 0f
        )
        Draw.color(Color.white)
        Icon.starSmall.draw(x, y, width, height)
      }
    }).size(60f).pad(-16f)
    stars.add(modInfo.stars.toString(), Styles.outlineLabel, 0.85f)
      .bottom().padBottom(4f).padLeft(-2f)
  }

  fun buildStatus(status: Table, icon: Drawable, information: String, color: Color) {
    status.image(icon).scaling(Scaling.fit).color(color).size(26f).pad(4f)
    status.add(information, 0.85f).color(color)
    status.row()
  }

  fun <T : Element> Cell<T>.addTip(tipText: String): Cell<T> {
    tooltip { t ->
      t.table(HeAssets.padGrayUIAlpha) { tip ->
        tip.add(tipText, Styles.outlineLabel)
      }
    }

    return this
  }

  fun resetModListCache(){
    modList = null
  }

  /**查询一个模组仓库的最新 release（包含 prerelease），供每个模组单独开启内测更新*/
  fun fetchBetaRelease(repo: String, callback: Cons<BetaRelease?>) {
    if (repo.isBlank() || repo == "???") {
      callback.get(null)
      return
    }
    listScope.launch {
      val result = try {
        val json = Downloader.getString(Vars.ghApi + "/repos/" + repo + "/releases?per_page=10")
        val releases = Jval.read(json).asArray()
        var bestRelease: Jval? = null
        var bestVersion = ""
        for (release in releases) {
          if (release.getBool("draft", false)) continue
          val version = (release.getString("tag_name") ?: "").trim().removePrefix("v").removePrefix("V")
          if (version.isEmpty()) continue
          if (bestRelease == null || compareReleaseVersion(bestVersion, version) < 0) {
            bestRelease = release
            bestVersion = version
          }
        }
        bestRelease?.let { release ->
          val (url, suffix) = resolveAssetTarget(release)
          BetaRelease(bestVersion, url, suffix)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.err("[helium] 获取内测 release 失败: @", e.toString())
        null
      }
      withContext(Dispatchers.Post) { callback.get(result) }
    }
  }

  fun getModList(
    index: Int = 0,
    refresh: Boolean = false,
    errHandler: Cons<Throwable>? = null,
    listener: Cons<OrderedMap<Name, ModListing>>,
  ) {
    if (index >= He.modJsonURLs.size) return
    if (refresh) resetModListCache()

    modList?.let {
      listener.get(it)
      return
    }

    listScope.launch {
      try {
        val list = fetchModList(index)
        withContext(Dispatchers.Post) { listener.get(list) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        withContext(Dispatchers.Post) { errHandler?.get(e) }
      }
    }
  }

  private suspend fun fetchModList(index: Int): OrderedMap<Name, ModListing> {
    val deferred: Deferred<OrderedMap<Name, ModListing>> = synchronized(listLock) {
      modList?.let { return it }

      listDeferred ?: listScope.async(CoroutineName("helium-mod-list-fetch")) {
        loadModList(index).also { modList = it }
      }.also { pending ->
        listDeferred = pending
        pending.invokeOnCompletion { synchronized(listLock) { if (listDeferred === pending) listDeferred = null } }
      }
    }

    return deferred.await()
  }

  private suspend fun loadModList(index: Int): OrderedMap<Name, ModListing> {
    var last: Throwable? = null

    for (i in index until He.modJsonURLs.size) {
      try {
        return parseModList(Downloader.getString(He.modJsonURLs[i], maxRetry = 0))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        last = e
      }
    }

    throw last ?: IllegalStateException("no available mod list url")
  }

  @Suppress("UNCHECKED_CAST")
  private fun parseModList(json: String): OrderedMap<Name, ModListing> {
    val list = JsonIO.json.fromJson(Seq::class.java, ModListing::class.java, json) as Seq<ModListing>
    val d = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'")
    val parser = Func { text: String ->
      try {
        return@Func d.parse(text)
      } catch (_: Exception) {
        return@Func Date()
      }
    }

    list.sortComparing { m -> parser.get(m!!.lastUpdated) }.reverse()

    val parsed = OrderedMap<Name, ModListing>()
    list.forEach { parsed[Name(it)] = it }

    return parsed
  }

  fun setupContentsList(
    desc: Table,
    contents: List<UnlockableContent>,
  ) {
    val n = (desc.width/Scl.scl(50f)).toInt()
    contents.forEachIndexed { i, c ->
      if (i > 0 && i%n == 0) desc.row()

      desc.button(TextureRegionDrawable(c.uiIcon), Styles.flati, Vars.iconMed) {
        Vars.ui.content.show(c)
      }.size(50f).with { im ->
        val click = im.clickListener
        im.update {
          im.image.color.lerp(
            if (!click.isOver) Color.lightGray else Color.white,
            0.4f*Time.delta
          )
        }
      }.tooltip(c.localizedName)
    }
  }

  /**
   * 单个 mod 的下载弹窗：内容就是一条 [ModDownloadBar]，由弹窗底部的"下载"按钮触发。
   */
  fun showDownloadModDialog(modInfo: ModListing, callback: Runnable) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("helium-mod-download"))
    val bar = ModDownloadBar(modInfo, scope)
    val title = Core.bundle[if (bar.isUpdate) "dialog.mods.updateMod" else "dialog.mods.downloadMod"]

    val dialog = UIUtils.showPane(
      title,
      ButtonEntry(
        Core.bundle["cancel"],
        Icon.cancel
      ) {
        bar.cancel()
        it.hide()
      },
      ButtonEntry(
        Core.bundle["misc.download"],
        Icon.download,
        disabled = { bar.downloading || bar.complete }
      ) {
        bar.start()
      }
    ) { t -> bar.buildContent(t, withButton = false) }

    dialog.hidden { if (!bar.complete) scope.cancel() }

    bar.onInstalled = {
      dialog.hide()
      UIUtils.showPane(
        title,
        ButtonEntry(Core.bundle["confirm"], Icon.ok) { d ->
          callback.run()
          d.hide()
        }
      ) { t -> bar.buildContent(t, withButton = false) }
    }
  }

  fun showDownloadAllDialog(mods: List<ModListing>, callback: Runnable) {
    val installable = mods.filter { ModStat.run { it.checkStatus().isValid() } }

    if (installable.isEmpty()) {
      UIUtils.showTip(null, Core.bundle["dialog.mods.installAllEmpty"])
      return
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("helium-mod-download-all"))
    val bars = installable.map { mod ->
      ModDownloadBar(mod, scope).also { it.onInstalled = { callback.run() } }
    }

    val dialog = UIUtils.showPane(
      Core.bundle["dialog.mods.installAll"],
      ButtonEntry(
        Core.bundle["cancel"],
        Icon.cancel
      ) {
        scope.cancel()
        it.hide()
      },
      ButtonEntry(
        Core.bundle["dialog.mods.downloadAll"],
        Icon.download
      ) {
        bars.forEach { bar ->
          if (!bar.isCurrent && !bar.downloading && !bar.complete) bar.start()
        }
      }
    ) { t ->
      bars.forEach { bar ->
        bar.buildContent(t)
        t.row()
      }
    }

    dialog.hidden { scope.cancel() }
  }
}

data class BetaRelease(val version: String, val url: String, val suffix: String)

class ModListing {
  var repo: String = "???"
  var name: String = "???"
  var internalName: String = "???"
  var subtitle: String? = null
  var author: String? = null
  var version: String = "???"
  var hidden: Boolean = false
  var lastUpdated: String = "???"
  var description: String? = null
  var minGameVersion: String? = null
  var hasScripts: Boolean = false
  var hasJava: Boolean = false
  var stars: Int = 0
  var releaseVersion: String? = null
  var releaseAssetUrl: String? = null
  var releaseSuffix: String? = null
  val latestVersion: String get() = releaseVersion ?: version

  fun checkStatus(): Int {
    var res = 0

    if (hasJava) res = res or JAR_MOD
    if (hasScripts) res = res or JS_MOD
    if (hidden) res = res or CLIENT_ONLY

    if (getMinMajor() < (if (hasJava) Vars.minJavaModGameVersion else Vars.minModGameVersion)) res = res or DEPRECATED
    if (!Version.isAtLeast(minGameVersion)) res = res or UNSUPPORTED

    return res
  }

  fun shortDescription(): String {
    return Strings.truncate(
      if (subtitle == null) (if (description == null || description!!.length > Vars.maxModSubtitleLength) "" else description) else subtitle,
      Vars.maxModSubtitleLength,
      "..."
    )
  }

  private fun getMinMajor(): Int {
    val ver: String = (if (minGameVersion == null) "0" else minGameVersion)!!
    val dot = ver.indexOf(".")
    return if (dot != -1) Strings.parseInt(ver.take(dot), 0)
           else Strings.parseInt(ver, 0)
  }

  override fun toString(): String {
    return "ModListing{" +
       "repo='" + repo + '\'' +
       ", name='" + name + '\'' +
       ", internalName='" + internalName + '\'' +
       ", author='" + author + '\'' +
       ", version='" + version + '\'' +
       ", lastUpdated='" + lastUpdated + '\'' +
       ", description='" + description + '\'' +
       ", minGameVersion='" + minGameVersion + '\'' +
       ", hasScripts=" + hasScripts +
       ", hasJava=" + hasJava +
       ", stars=" + stars +
       '}'
  }
}

class Name(
  author: String,
  name: String,
){
  val author = author.lowercase()
  val name = name.lowercase()

  private val hash = author.hashCode()*31 xor 31 + name.hashCode() xor 31

  constructor(loaded: Mods.LoadedMod): this(loaded.meta.author?:"*", loaded.name)
  constructor(loaded: ModListing): this(loaded.author?:"*", loaded.internalName)

  override fun hashCode(): Int {
    return hash
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is Name) return false

    if (author != "*" && author != other.author) return false
    if (name != other.name) return false

    return true
  }

  override fun toString() = "$author-$name"
}

internal fun resolveAssetTarget(json: Jval): Pair<String, String> {
  val assets = json.get("assets").asArray()

  val dexed = assets.find { it.getString("name").startsWith("dexed") && it.getString("name").endsWith(".jar") }
  val jar = dexed ?: assets.find { it.getString("name").endsWith(".jar") }
  val archive = jar ?: assets.find { it.getString("name").endsWith(".zip") }
  val suffix = if (dexed == null && jar == null) ".zip" else ".jar"

  return (archive?.getString("browser_download_url") ?: json.getString("zipball_url")) to suffix
}

class ModDownloadBar(
  val modInfo: ModListing,
  private val scope: CoroutineScope,
) {
  companion object {
    private val apiGate = Semaphore(3)
  }

  var onInstalled: () -> Unit = {}

  @Volatile
  var progress = 0f
    private set

  @Volatile
  var complete = false
    private set

  @Volatile
  var failed = false
    private set

  @Volatile
  var downloading = false
    private set

  private val loaded: Mods.LoadedMod? get() = Vars.mods.getMod(modInfo.internalName)

  private var job: Job? = null

  val isCurrent: Boolean get() = loaded?.meta?.version == modInfo.latestVersion
  val isUpdate: Boolean get() = loaded?.let {
    it.meta.version != modInfo.latestVersion && compareReleaseVersion(it.meta.version, modInfo.latestVersion) < 0
  } == true

  fun start() {
    if (job?.isActive == true || complete) return

    downloading = true
    failed = false
    progress = 0f

    job = scope.launch {
      val self = coroutineContext[Job]

      try {
        val target = try {
          apiGate.withPermit { resolveDownloadTarget() }
        }
        catch (e: CancellationException) {
          throw e
        }
        catch (e: Throwable) {
          fail(e, "dialog.mods.checkFailed")
          return@launch
        }

        val file = Vars.modDirectory.child("tmp").child(modInfo.internalName + target.second)

        try {
          Downloader.downloadToFile(target.first, file, progressBack = { p -> progress = p })
        }
        catch (e: CancellationException) {
          file.delete()
          throw e
        }
        catch (e: Throwable) {
          file.delete()
          fail(e, "dialog.mods.downloadFailed")
          return@launch
        }

        withContext(NonCancellable + Dispatchers.Post) {
          if (self?.isActive == true) install(file) else file.delete()
        }
      }
      finally {
        if (!complete) downloading = false
      }
    }
  }

  private suspend fun resolveDownloadTarget(): Pair<String, String> {
    val json = Jval.read(Downloader.getString(Vars.ghApi + "/repos/" + modInfo.repo + "/releases/latest"))

    return resolveAssetTarget(json)
  }

  fun cancel() {
    job?.cancel()
    job = null
    downloading = false
  }

  fun buildContent(content: Table, withButton: Boolean = true) {
    val repoStr = modInfo.repo.replace("/", "_")
    val iconLink = "https://raw.githubusercontent.com/EB-wilson/HeMindustryMods/master/icons/$repoStr"
    val icon = Downloader.downloadLazyDrawable(iconLink, Core.atlas.find("nomap"))

    content.table(HeAssets.darkGrayUIAlpha) { cont ->
      cont.table(Tex.buttonSelect) { t ->
        t.image(icon).scaling(Scaling.fit).size(80f)
      }.pad(10f).margin(4f).size(88f)

      cont.stack(
        Table { info -> buildInfo(info) },
        Table { info -> buildStatus(info) },
      ).pad(12f).padLeft(4f).growX().fillY().minWidth(420f)

      if (withButton) {
        cont.table { buttons ->
          buttons.defaults().size(48f).pad(4f)

          buttons.button(Icon.downloadSmall, Styles.clearNonei, 48f) { start() }
            .disabled { downloading || complete }
            .update { b ->
              b.image.setScale(0.9f)
              b.style.imageUpColor = when {
                complete -> Pal.heal
                failed -> Color.crimson
                else -> Color.white
              }
            }
        }.pad(8f)
      }
    }.margin(6f).growX().fillY()
  }

  private fun buildInfo(info: Table) {
    info.left().top().defaults().left().pad(3f)
    info.add(modInfo.name).color(Pal.accent)
    info.row()

    val installed = loaded
    when {
      installed == null -> info.add(modInfo.latestVersion)
      installed.meta.version == modInfo.latestVersion ->
        info.add("[lightgray]${installed.meta.version}  " + Core.bundle["dialog.mods.installed"])
      isUpdate ->
        info.add("[lightgray]${installed.meta.version}  >>>  [accent]${modInfo.latestVersion}")
      else ->
        info.add("[lightgray]${installed.meta.version}  >>>  ${modInfo.latestVersion}" + Core.bundle["dialog.mods.reinstall"])
    }

    info.row()
    info.table { bar ->
      bar.add(
        Bar(
          {
            when {
              failed -> Core.bundle["dialog.mods.downloadFailed"]
              complete -> Core.bundle["dialog.mods.downloadComplete"]
              else -> Core.bundle.format(
                "dialog.mods.downloading",
                if (progress < 0) (-progress).toStoreSize()
                else "${Mathf.round(progress*100)}%"
              )
            }
          },
          { if (failed) Color.crimson else Pal.accent },
          { if (progress < 0) 1f else progress }
        )
      ).growX().pad(6f).height(22f).visible { downloading || complete || failed }
    }.grow()
  }

  private fun buildStatus(info: Table) {
    info.top().right().defaults().right().top()
    info.table { status ->
      status.top().right().defaults().size(26f).pad(4f)
      ModsDialogHelper.buildModAttrIcons(status, modInfo.checkStatus())
    }.fill()
    info.row()
    info.table { stars ->
      stars.bottom().right()
      ModsDialogHelper.buildStars(stars, modInfo)
    }
  }

  private suspend fun fail(error: Throwable, messageKey: String) {
    downloading = false
    failed = true

    Log.err(error)
    withContext(Dispatchers.Post) { UIUtils.showException(error, Core.bundle[messageKey]) }
  }

  private fun install(file: Fi) {
    try {
      if (isUpdate) loaded?.also { Vars.mods.removeMod(it) }

      Vars.mods.importMod(file)
      file.delete()

      complete = true
      downloading = false
      onInstalled()
    }
    catch (e: Exception) {
      Log.err(e)
      UIUtils.showException(e, Core.bundle["dialog.mods.downloadFailed"])
    }
  }
}