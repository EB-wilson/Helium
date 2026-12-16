package helium.ui.dialogs.modpacker

import arc.Core
import arc.func.Cons
import arc.graphics.Color
import arc.input.KeyCode
import arc.scene.ui.Button
import arc.scene.ui.TextField
import arc.scene.ui.layout.Scl
import arc.scene.ui.layout.Table
import arc.struct.Seq
import arc.util.Align
import arc.util.Scaling
import helium.ui.elements.CullTable
import mindustry.Vars
import mindustry.game.Schematic
import mindustry.gen.Icon
import mindustry.gen.Tex
import mindustry.input.Binding
import mindustry.ui.Styles
import mindustry.ui.dialogs.BaseDialog
import mindustry.ui.dialogs.SchematicsDialog
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.max

private const val tagHeight = 42f

/**
 * 整合包导出时的蓝图选择器。
 *
 * 布局与交互参考原版 Helium 的 SelectSchematicDialog：搜索框、标签筛选条、蓝图画廊，
 * 每张蓝图带信息/导出/编辑/删除（或工坊链接）按钮。
 * 原版通过 UniverseKit 反射 SchematicsDialog 的私有字段；这里改为独立 BaseDialog 自己维护
 * 搜索和标签状态，蓝图操作全部走以下公开 API：
 * - Vars.ui.schematics.showInfo/showExport/showEdit
 * - Vars.schematics.all/remove
 * - Schematic.labels/save
 * 不涉及反射游戏私有字段。
 */
class SelectSchematicDialog : BaseDialog(Core.bundle["schematics"]) {
  private val ignoreSymbols = Pattern.compile("[`~!@#$%^&*()\\-_=+{}|;:'\",<.>/?]")

  private var handle: Cons<Schematic> = Cons { }
  private var search = ""
  private var tagsCache: List<String>? = null
  private var lastCols = -1
  private val selectedTags = LinkedHashSet<String>()

  /**原版在 Core.settings 的 schematic-tags 里维护全局标签列表，这里沿用同一键*/
  @Suppress("UNCHECKED_CAST")
  private val globalTags: Seq<String> =
    Core.settings.getJson("schematic-tags", Seq::class.java, String::class.java) { Seq<String>() } as Seq<String>
  private lateinit var searchField: TextField
  private val tagTable = Table().left()
  private val grid = CullTable().top()
  private val cardCache = HashMap<Schematic, Button>()
  private var tagEditor: BaseDialog? = null
  private var tagEditorList: Table? = null

  init {
    addCloseButton()
    cont.top()
    cont.clearChildren()

    cont.table { s ->
      s.left()
      s.image(Icon.zoom)
      searchField = s.field("") { value ->
        if (value != search) {
          search = value
          rebuildPane()
        }
      }.growX().get()
      searchField.setMessageText("@schematic.search")
      searchField.clicked(KeyCode.mouseRight) {
        if (search.isNotEmpty()) {
          search = ""
          searchField.clearText()
          rebuildPane()
        }
      }
    }.fillX().padBottom(4f)
    cont.row()

    cont.table { inner ->
      inner.left()
      inner.add("@schematic.tags").padRight(4f)
      inner.pane(Styles.noBarPane) { t ->
        t.add(tagTable).growX().left()
      }.fillX().height(tagHeight).scrollY(false)
      inner.button(Icon.pencilSmall) { showAllTags() }.size(tagHeight).pad(2f)
        .tooltip("@schematic.edittags")
    }.height(tagHeight).fillX()
    cont.row()

    cont.pane { t ->
      t.add(grid).growX().top()
    }.grow().scrollX(false)

    shown {
      tagsCache = null
      rebuildAll()
    }
    // 键盘弹出/收起只改高度时不必重建全部蓝图；只有列数变化才重构网格。
    resized {
      val cols = columnCount()
      if (cols != lastCols) {
        lastCols = cols
        rebuildPane()
      }
    }
  }

  /**旧实现公开过 setup()，保留同名入口避免外部调用出现 NoSuchMethodError；界面已在 init 中构建，这里刷新列表。*/
  fun setup() {
    rebuildAll()
  }

  fun show(callback: Cons<Schematic>) {
    handle = callback
    show()
  }

  private fun allTags(): List<String> {
    tagsCache?.let { return it }
    val set = java.util.TreeSet<String>()
    globalTags.forEach { set.add(it) }
    Vars.schematics.all().forEach { s -> s.labels.forEach { set.add(it) } }
    return set.toList().also { tagsCache = it }
  }

  private fun columnCount(): Int = max((Core.graphics.width / Scl.scl(230f)).toInt(), 1)

  private fun searchText(): String =
    if (search.isEmpty()) "" else ignoreSymbols.matcher(search.lowercase(Locale.getDefault())).replaceAll("")

  private fun saveGlobalTags() {
    Core.settings.putJson("schematic-tags", String::class.java, globalTags)
  }

  private fun matches(s: Schematic, query: String): Boolean {
    if (selectedTags.isNotEmpty() && !selectedTags.all { s.labels.contains(it) }) return false
    if (query.isNotEmpty()) {
      val name = ignoreSymbols.matcher(s.name().lowercase(Locale.getDefault())).replaceAll("")
      if (!name.contains(query)) return false
    }
    return true
  }

  private fun rebuildAll() {
    rebuildTags()
    rebuildPane()
  }

  private fun rebuildTags() {
    tagTable.clearChildren()
    tagTable.defaults().pad(2f).height(tagHeight)
    for (tag in allTags()) {
      tagTable.button(tag, Styles.togglet) {
        if (!selectedTags.remove(tag)) selectedTags.add(tag)
        rebuildPane()
      }.checked(selectedTags.contains(tag)).with { c -> c!!.getLabel().setWrap(false) }
    }
    tagTable.invalidateHierarchy()
  }

  private fun rebuildPane() {
    grid.clearChildren()
    val cols = columnCount().also { lastCols = it }
    val query = searchText()
    var count = 0
    for (s in Vars.schematics.all()) {
      if (!matches(s, query)) continue
      // 卡片本身与该蓝图绑定，搜索/标签筛选只复用，不重新创建 SchematicImage 和按钮。
      grid.add(cardCache.getOrPut(s) { buildCard(s) }).pad(4f)
      if (++count % cols == 0) grid.row()
    }
    if (count == 0) {
      if (search.isNotEmpty() || selectedTags.isNotEmpty()) grid.add("@none.found")
      else grid.add("@none").color(Color.lightGray)
    }
    grid.invalidateHierarchy()
  }

  private fun buildCard(s: Schematic): Button {
    val card = Button(Styles.flati)
    card.top()
    card.margin(0f)
    card.table { buttons ->
      buttons.left()
      buttons.defaults().size(50f)
      val style = Styles.emptyi

      buttons.button(Icon.info, style) { Vars.ui.schematics.showInfo(s) }.tooltip("@info.title")
      buttons.button(Icon.upload, style) { Vars.ui.schematics.showExport(s) }.tooltip("@editor.export")
      buttons.button(Icon.pencil, style) {
        cardCache.remove(s)
        Vars.ui.schematics.showEdit(s)
      }.tooltip("@schematic.edit")
      if (s.hasSteamID()) {
        buttons.button(Icon.link, style) { Vars.platform.viewListing(s) }.tooltip("@view.workshop")
      } else {
        buttons.button(Icon.trash, style) {
          if (s.mod != null) {
            Vars.ui.showInfo(Core.bundle.format("mod.item.remove", s.mod.meta.displayName))
          } else {
            Vars.ui.showConfirm("@confirm", "@schematic.delete.confirm") {
              Vars.schematics.remove(s)
              cardCache.remove(s)
              tagsCache = null
              rebuildPane()
            }
          }
        }.tooltip("@save.delete")
      }
    }.growX().height(50f)
    card.row()
    card.stack(SchematicsDialog.SchematicImage(s).setScaling(Scaling.fit), Table { n ->
      n.top()
      n.table(Styles.black3) { c ->
        val label = c.add(s.name()).style(Styles.outlineLabel).color(Color.white).top().growX()
          .maxWidth(200f - 8f).get()
        label.setEllipsis(true)
        label.setAlignment(Align.center)
      }.growX().margin(1f).pad(4f).maxWidth(Scl.scl(200f - 8f)).padBottom(0f)
    }).size(200f)
    card.style.up = Tex.pane
    card.clicked {
      if (card.childrenPressed()) return@clicked
      handle.get(s)
      hide()
    }
    return card
  }

  /**原版 showAllTags 的公开 API 重写：重命名/删除标签时遍历所有蓝图并保存*/
  private fun showAllTags() {
    val dialog = BaseDialog(Core.bundle["schematic.edittags"])
    dialog.addCloseButton()
    val list = Table().top()
    tagEditor = dialog
    tagEditorList = list
    dialog.cont.pane { p ->
      p.add(list).growX().top()
    }.grow().scrollX(false)
    rebuildTagEditor()
    dialog.hidden {
      tagEditor = null
      tagEditorList = null
    }
    dialog.show()
  }

  private fun rebuildTagEditor() {
    val list = tagEditorList ?: return
    list.clearChildren()
    val tags = allTags()
    list.button(Core.bundle["schematic.addtag"], Icon.add, Styles.grayt, 42f) { addTag() }
      .growX().pad(4f).left()
    list.row()
    if (tags.isEmpty()) {
      list.add("@none").color(Color.lightGray)
      list.invalidateHierarchy()
      return
    }
    for (tag in tags) {
      list.table { row ->
        row.left()
        row.add(tag).growX().left()
        row.button(Icon.pencil, Styles.emptyi) { renameTag(tag) }.size(42f)
          .tooltip("@schematic.renametag")
        row.button(Icon.trash, Styles.emptyi) { deleteTag(tag) }.size(42f)
          .tooltip("@save.delete")
      }.growX().pad(4f)
      list.row()
    }
    list.invalidateHierarchy()
  }

  /**原版 showNewTag 的公开 API 重写：新增进全局标签列表*/
  private fun addTag() {
    Vars.ui.showTextInput(Core.bundle["schematic.addtag"], "", "") { input ->
      val tag = input.trim()
      if (tag.isEmpty()) return@showTextInput
      if (globalTags.contains(tag)) {
        Vars.ui.showInfo("@schematic.tagexists")
      } else {
        globalTags.add(tag)
        saveGlobalTags()
        tagsCache = null
        rebuildAll()
        rebuildTagEditor()
      }
    }
  }

  private fun renameTag(old: String) {
    Vars.ui.showTextInput(Core.bundle["schematic.renametag"], old, old) { input ->
      val newTag = input.trim()
      if (newTag.isNotEmpty() && newTag != old) {
        for (s in Vars.schematics.all()) {
          if (s.labels.contains(old)) {
            s.labels.remove(old)
            if (!s.labels.contains(newTag)) s.labels.add(newTag)
            s.save()
          }
        }
        globalTags.replace(old, newTag)
        saveGlobalTags()
        selectedTags.remove(old)
        selectedTags.add(newTag)
        tagsCache = null
        rebuildAll()
        rebuildTagEditor()
      }
    }
  }

  private fun deleteTag(tag: String) {
    Vars.ui.showConfirm("@confirm", "@schematic.tagdelconfirm") {
      for (s in Vars.schematics.all()) {
        if (s.labels.contains(tag)) {
          s.labels.remove(tag)
          s.save()
        }
      }
      globalTags.remove(tag)
      saveGlobalTags()
      selectedTags.remove(tag)
      tagsCache = null
      rebuildAll()
      rebuildTagEditor()
    }
  }

}
