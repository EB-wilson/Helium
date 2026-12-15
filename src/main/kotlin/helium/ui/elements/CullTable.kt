package helium.ui.elements

import arc.func.Cons
import arc.math.geom.Rect
import arc.scene.Group
import arc.scene.style.Drawable
import arc.scene.ui.layout.Table

/** 只绘制视口内子项的 Table，避免长列表把屏幕外卡片也画出来。 */
class CullTable : Table {
  constructor() : super()
  constructor(background: Drawable?) : super(background)
  constructor(build: Cons<Table>) : super(build)
  constructor(background: Drawable?, build: Cons<Table>) : super(background, build)

  override fun drawChildren() {
    cullingArea?.also { widgetAreaBounds ->
      children.forEach { widget ->
        if (widget is Group) {
          val set = widget.cullingArea ?: Rect()
          set.set(widgetAreaBounds)
          set.x -= widget.x
          set.y -= widget.y
          widget.setCullingArea(set)
        }
      }
    }
    super.drawChildren()
  }
}
