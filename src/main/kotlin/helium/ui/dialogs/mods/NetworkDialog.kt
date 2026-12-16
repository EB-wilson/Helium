package helium.ui.dialogs.mods

import arc.Core
import arc.graphics.Color
import arc.scene.style.Drawable
import arc.scene.ui.TextButton
import arc.scene.ui.layout.Table
import arc.util.Scaling
import helium.net.Http
import helium.ui.HeAssets
import helium.ui.UIUtils.line
import mindustry.Vars
import mindustry.gen.Icon
import mindustry.graphics.Pal
import mindustry.ui.Styles
import mindustry.ui.dialogs.BaseDialog

/**
 * 网络状态面板：
 * - 路由模式可自动，也可手动指定直连/镜像（手动路线优先，失败仍会回退其余路线）
 * - 镜像分「内置镜像」「自定义镜像」两组，可折叠并记住上次状态
 * - 自定义镜像可添加、删除，保存在 Core.settings
 */
class NetworkDialog(private val onChanged: () -> Unit = {}) : BaseDialog(Core.bundle["dialog.mods.network"]) {
  private val routeRows = Table().top()
  private val probeListener = Runnable { if (isShown) fillRows() }
  private var checking = false
  private var forcePending = false
  private var builtinOpen = Core.settings.getBool(KEY_BUILTIN_OPEN, true)
  private var customOpen = Core.settings.getBool(KEY_CUSTOM_OPEN, true)

  init {
    // 关闭按钮不继承 BaseDialog 的固定 210 宽，改为与另外两个按钮一起 growX 自适应。
    addCloseListener()
    hidden {
      forcePending = false
      Http.removeProbeListener(probeListener)
      Http.unwatchLatency(this)
    }
    cont.top()
    cont.add(Core.bundle["dialog.mods.network.note"]).color(Color.lightGray)
      .wrap().growX().left().pad(6f).row()

    cont.pane(Styles.smallPane) { p ->
      p.add(routeRows).growX().top()
    }.grow().padTop(10f).scrollX(false)
    fillRows()
    Http.addProbeListener(probeListener)
    Http.watchLatency(this)
    refreshOnOpen()

    buttons.defaults().growX().height(58f).pad(6f)
    buttons.button(Core.bundle["back"], Icon.left, Styles.grayt, 46f) { hide() }
    buttons.button(Core.bundle["dialog.mods.network.refresh"], Icon.refresh, Styles.grayt, 46f) {
      forceRefresh()
    }
    buttons.button(Core.bundle["dialog.mods.network.clearCache"], Icon.trash, Styles.grayt, 46f) {
      Http.clearCache()
      fillRows()
      Vars.ui.showInfoFade(Core.bundle["dialog.mods.network.cacheCleared"])
    }
  }

  /**每次打开面板自动测速；按钮走强制刷新，即使正在检测也会再排一轮*/
  private fun refreshOnOpen() {
    if (!checking) forceRefresh()
  }

  private fun forceRefresh() {
    if (checking) {
      forcePending = true
      return
    }
    checking = true
    fillRows()
    Http.probeAsync(force = true) {
      if (forcePending) {
        forcePending = false
        checking = false
        forceRefresh()
      } else {
        checking = false
        fillRows()
      }
    }
  }

  /**列间留空，颜色与背景一致，不是画线*/
  private fun columnGap(row: Table) {
    row.image().width(5f).growY().color(COLUMN_GAP)
  }

  private fun routeLabel(): String {
    val selection = Http.routeSelection() ?: return Core.bundle["dialog.mods.network.route.auto"]
    if (selection.isEmpty()) return Core.bundle["dialog.mods.network.direct"]
    return selection.removePrefix("https://").removePrefix("http://").trimEnd('/')
  }

  private fun fillRows() {
    routeRows.clearChildren()

    if (checking) {
      routeRows.add(Core.bundle["dialog.mods.network.checking"]).color(Color.lightGray).padBottom(6f)
      routeRows.row()
    }

    routeRows.table(HeAssets.grayUIAlpha) { header ->
      header.left()
      header.add(Core.bundle["dialog.mods.network.route"]).padLeft(8f).padRight(8f)
      header.button(routeLabel(), Styles.flatt) { showRouteChooser() }
        .growX().height(38f).left().pad(4f)
    }.growX().pad(6f)
    routeRows.row()

    val routes = Http.routeStatus()
    val downloadRoute = Http.activeDownloadRoute()
    val detectRoute = Http.activeDetectRoute()
    val direct = routes.filter { it.isDirect }
    val builtin = routes.filter { !it.isDirect && it.builtin }
    val custom = routes.filter { !it.isDirect && !it.builtin }

    // 表头：和下面的行使用完全相同的列宽，位置一一对应。
    routeRows.table(HeAssets.grayUIAlpha) { header ->
      header.left()
      header.add(Core.bundle["dialog.mods.network.legend.signal"]).width(28f).center()
      columnGap(header)
      header.add(Core.bundle["dialog.mods.network.legend.route"]).growX().left().padLeft(8f)
      columnGap(header)
      header.add(Core.bundle["dialog.mods.network.legend.download"]).width(64f).center()
      columnGap(header)
      header.add(Core.bundle["dialog.mods.network.legend.detect"]).width(64f).center()
      columnGap(header)
      header.add(Core.bundle["dialog.mods.network.legend.type"]).width(64f).right().padLeft(4f)
      columnGap(header)
      header.add(Core.bundle["dialog.mods.network.legend.latency"]).width(96f).right().padLeft(8f)
      columnGap(header)
      header.add(Core.bundle["dialog.mods.network.legend.action"]).width(30f).center()
    }.growX().pad(4f)
    routeRows.row()

    direct.forEach { routeRow(it, downloadRoute, detectRoute, removable = false) }

    routeRows.table(HeAssets.grayUIAlpha) { header ->
      header.left()
      header.button(
        "${Core.bundle["dialog.mods.network.builtin"]} (${builtin.size})",
        if (builtinOpen) Icon.upOpen else Icon.downOpen,
        Styles.flatt
      ) {
        builtinOpen = !builtinOpen
        Core.settings.put(KEY_BUILTIN_OPEN, builtinOpen)
        fillRows()
      }.growX().height(38f).left().pad(8f)
    }.growX().padTop(6f)
    routeRows.row()
    if (builtinOpen) {
      if (builtin.isEmpty()) {
        routeRows.add("@none").color(Color.lightGray).pad(8f).left()
        routeRows.row()
      } else {
        builtin.forEach { routeRow(it, downloadRoute, detectRoute, removable = false) }
      }
    }

    routeRows.table(HeAssets.grayUIAlpha) { header ->
      header.left()
      header.button(
        "${Core.bundle["dialog.mods.network.custom"]} (${custom.size})",
        if (customOpen) Icon.upOpen else Icon.downOpen,
        Styles.flatt
      ) {
        customOpen = !customOpen
        Core.settings.put(KEY_CUSTOM_OPEN, customOpen)
        fillRows()
      }.growX().height(38f).left().pad(8f)
      header.button(Icon.add, Styles.emptyi) { showAddCustomMirror() }
        .size(38f).pad(4f).tooltip(Core.bundle["dialog.mods.network.add"])
    }.growX().padTop(6f)
    routeRows.row()
    if (customOpen) {
      if (custom.isEmpty()) {
        routeRows.add("@none").color(Color.lightGray).pad(8f).left()
        routeRows.row()
      } else {
        custom.forEach { routeRow(it, downloadRoute, detectRoute, removable = true) }
      }
    }
    routeRows.invalidateHierarchy()
    onChanged()
  }

  private fun routeRow(
    route: Http.RouteInfo,
    downloadRoute: Http.RouteInfo?,
    detectRoute: Http.RouteInfo?,
    removable: Boolean,
  ) {
    routeRows.table(HeAssets.grayUIAlpha) { row ->
      row.left()
      row.image(signalDrawable(route)).size(28f).scaling(Scaling.fit)
        .color(signalColor(route))
      columnGap(row)
      val label = if (route.isDirect) {
        Core.bundle["dialog.mods.network.direct"]
      } else {
        route.url.removePrefix("https://").removePrefix("http://").trimEnd('/')
      }
      row.add(label).padLeft(8f).growX().left()
      columnGap(row)

      // 下载 API 与检测 API 分别用不同颜色的对勾；表头、对勾、类型、延迟列固定宽度。
      row.table { mark ->
        if (route == downloadRoute) mark.image(Icon.ok).size(20f).color(COLOR_DOWNLOAD)
      }.width(64f).center()
      columnGap(row)
      row.table { mark ->
        if (route == detectRoute) mark.image(Icon.ok).size(20f).color(COLOR_DETECT)
      }.width(64f).center()
      columnGap(row)
      row.add(if (route.apiEnabled) Core.bundle["dialog.mods.network.api"] else Core.bundle["dialog.mods.network.resource"])
        .width(64f).right().padLeft(4f).color(if (route.apiEnabled) Pal.accent else Pal.lightishGray)
      columnGap(row)
      val latency = when {
        !route.tested -> Core.bundle["dialog.mods.network.unknown"]
        !route.reachable -> Core.bundle["dialog.mods.network.unreachable"]
        else -> "${route.latencyMs} ms"
      }
      row.add(latency).width(96f).right().padLeft(8f)
        .color(if (route.reachable) Pal.accent else Pal.lightishGray)
      columnGap(row)
      if (removable) {
        row.button(Icon.trash, Styles.emptyi) {
          Http.removeCustomMirror(route.url)
          fillRows()
        }.size(30f).padLeft(4f).tooltip(Core.bundle["dialog.mods.network.remove"])
      } else {
        row.add("").width(30f)
      }
    }.growX().pad(4f)
    routeRows.row()
  }

  private fun showRouteChooser() {
    val dialog = BaseDialog(Core.bundle["dialog.mods.network.route.title"])
    dialog.addCloseButton()
    val list = Table().top()
    dialog.cont.pane { p -> p.add(list).growX().top() }.grow().scrollX(false)

    fun option(label: String, selection: String?, selected: Boolean) {
      list.button(label, Styles.togglet) {
        Http.setRouteSelection(selection)
        dialog.hide()
        fillRows()
      }.checked(selected).growX().left().pad(4f)
      list.row()
    }

    val current = Http.routeSelection()
    option(Core.bundle["dialog.mods.network.route.auto"], null, current == null)
    option(Core.bundle["dialog.mods.network.direct"], "", current == "")
    for (route in Http.routeStatus()) {
      if (route.isDirect) continue
      val label = route.url.removePrefix("https://").removePrefix("http://").trimEnd('/') +
        if (route.apiEnabled) "" else " [${Core.bundle["dialog.mods.network.resource"]}]"
      option(label, route.url, current == route.url)
    }
    dialog.show()
  }

  private fun showAddCustomMirror() {
    val dialog = BaseDialog(Core.bundle["dialog.mods.network.add.title"])
    dialog.addCloseButton()
    var input = ""
    var api = true

    dialog.cont.add(Core.bundle["dialog.mods.network.add.hint"])
      .color(Color.lightGray).wrap().growX().left().pad(8f).row()
    dialog.cont.field("") { input = it }.growX().pad(8f).row()
    dialog.cont.check(Core.bundle["dialog.mods.network.add.api"], true) { api = it }
      .left().pad(8f).row()

    dialog.buttons.button(Core.bundle["dialog.mods.network.add"], Icon.ok, Styles.grayt, 46f) {
      when (Http.addCustomMirror(input, api)) {
        Http.MirrorAddResult.OK -> {
          dialog.hide()
          fillRows()
        }
        Http.MirrorAddResult.INVALID -> Vars.ui.showInfoFade(Core.bundle["dialog.mods.network.add.invalid"])
        Http.MirrorAddResult.EXISTS -> Vars.ui.showInfoFade(Core.bundle["dialog.mods.network.add.exists"])
      }
    }.height(58f).pad(6f).growX()

    dialog.show()
  }

  companion object {
    /**信号等级：0 未测试、1 不可达、2 慢、3 中、4 好*/
    fun signalLevel(route: Http.RouteInfo?): Int = when {
      route == null || !route.tested -> 0
      !route.reachable -> 1
      route.latencyMs <= 600 -> 4
      route.latencyMs <= 2000 -> 3
      else -> 2
    }

    fun signalDrawable(route: Http.RouteInfo?): Drawable = when {
      route == null || !route.tested -> HeAssets.signal3
      !route.reachable -> HeAssets.signal0
      route.latencyMs <= 600 -> HeAssets.signal3
      route.latencyMs <= 2000 -> HeAssets.signal2
      else -> HeAssets.signal1
    }

    fun signalColor(route: Http.RouteInfo?): Color = when {
      route == null || !route.tested || !route.reachable -> Color.gray
      route.latencyMs <= 600 -> COLOR_GOOD
      route.latencyMs <= 2000 -> COLOR_MEDIUM
      else -> COLOR_BAD
    }

    private val COLOR_GOOD = Color.valueOf("63d16b")
    private val COLOR_MEDIUM = Color.valueOf("ffd34d")
    private val COLOR_BAD = Color.valueOf("ff5b5b")
    private val COLOR_DOWNLOAD = Color.valueOf("ffd34d")
    private val COLOR_DETECT = Color.valueOf("ffd34d")
    private val COLUMN_GAP = Color.valueOf("0e0e0e")
    private const val KEY_BUILTIN_OPEN = "helium-http-builtin-open"
    private const val KEY_CUSTOM_OPEN = "helium-http-custom-open"
  }
}
