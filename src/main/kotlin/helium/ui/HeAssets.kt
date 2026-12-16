package helium.ui

import arc.graphics.Color
import arc.graphics.g2d.Lines
import arc.scene.style.BaseDrawable
import arc.scene.style.Drawable
import arc.scene.style.TextureRegionDrawable
import arc.scene.ui.layout.Scl
import arc.util.Time
import arc.util.Tmp
import helium.Helium
import helium.graphics.DrawUtils
import helium.graphics.EdgeLineStripDrawable
import helium.graphics.FillStripDrawable
import helium.graphics.StripDrawable
import mindustry.gen.Tex
import mindustry.graphics.Pal

object HeAssets {
  val lightBlue = Color.valueOf("D3FDFF")

  lateinit var heIcon: Drawable
  lateinit var program: Drawable
  lateinit var java: Drawable
  lateinit var javascript: Drawable

  lateinit var loading: Drawable
  lateinit var networkError: Drawable
  lateinit var signal3: Drawable
  lateinit var signal2: Drawable
  lateinit var signal1: Drawable
  lateinit var signal0: Drawable
  private val signalStacks = arrayOfNulls<Drawable>(25)

  lateinit var transparent: Drawable
  lateinit var grayUI: Drawable
  lateinit var grayUIAlpha: Drawable
  lateinit var darkGrayUI: Drawable
  lateinit var darkGrayUIAlpha: Drawable
  lateinit var padGrayUIAlpha: Drawable
  lateinit var slotsBack: Drawable

  lateinit var whiteStrip: StripDrawable
  lateinit var whiteEdge: StripDrawable
  lateinit var innerLight: StripDrawable
  lateinit var outerLight: StripDrawable

  /**上下合并信号：top/bottom 0=未测试 1=不可达 2=慢 3=中 4=好*/
  fun signalStack(top: Int, bottom: Int): Drawable {
    val t = top.coerceIn(0, 4)
    val b = bottom.coerceIn(0, 4)
    val index = t * 5 + b
    signalStacks[index]?.let { return it }
    val name = "signal-stack-$t$b"
    val drawable = runCatching { Helium.getDrawable<Drawable>(name) }.getOrNull()
    return drawable?.also { signalStacks[index] = it } ?: Tex.whiteui
  }

  fun load(){
    heIcon = Helium.getDrawable("helium")
    program = Helium.getDrawable("program")
    java = Helium.getDrawable("java")
    javascript = Helium.getDrawable("javascript")

    loading = object: BaseDrawable(){
      override fun draw(x: Float, y: Float, width: Float, height: Float) {
        val r1 = Time.globalTime*2
        val r2 = Time.globalTime
        val ang = (r1 - r2)%720 - 360f
        Lines.stroke(Scl.scl(4f))
        DrawUtils.arc(
          x + width/2, y + height/2,
          width/2.3f, ang, r1
        )
      }
    }
    networkError = Helium.getDrawable("network-error")
    signal3 = Helium.getDrawable("signal3")
    signal2 = Helium.getDrawable("signal2")
    signal1 = Helium.getDrawable("signal1")
    signal0 = Helium.getDrawable("signal0")

    slotsBack = Helium.getDrawable("slots-back")

    val white = Tex.whiteui as TextureRegionDrawable
    transparent = white.tint(Color.clear)
    grayUI = white.tint(Pal.darkerGray)
    grayUIAlpha = white.tint(Tmp.c1.set(Pal.darkerGray).a(0.7f))
    darkGrayUI = white.tint(Pal.darkestGray)
    darkGrayUIAlpha = white.tint(Tmp.c1.set(Pal.darkestGray).a(0.7f))
    padGrayUIAlpha = white.tint(Tmp.c1.set(Pal.darkerGray).a(0.7f)).also {
      it.leftWidth = 8f
      it.rightWidth = 8f
      it.topHeight = 8f
      it.bottomHeight = 8f
    }

    whiteStrip = FillStripDrawable(Color.white)
    whiteEdge = EdgeLineStripDrawable(Scl.scl(3f), Color.white)
    innerLight = FillStripDrawable(Color.white.cpy().a(0f), Color.white)
    outerLight = FillStripDrawable(Color.white, Color.white.cpy().a(0f))
  }
}