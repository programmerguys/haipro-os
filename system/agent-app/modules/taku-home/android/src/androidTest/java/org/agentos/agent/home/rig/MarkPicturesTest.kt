package org.agentos.agent.home.rig

import android.os.SystemClock
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.skydive.InkPoint
import org.agentos.agent.live.skydive.InputVisual
import org.agentos.agent.live.skydive.SkydiveInk
import org.agentos.agent.live.skydive.overlay.SkydiveInkOverlay
import org.junit.After
import org.junit.Rule
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/** Pictures of everything Taku Live draws over an app, for a person to look at. */
internal class MarkPicturesTest {
  @get:Rule val rig = TakuLiveRig()

  @After fun lightAgain() { rig.shell("cmd uimode night no") }

  private fun at(x: Double, y: Double) = InkPoint((x * rig.display.width).toFloat(), (y * rig.display.height).toFloat())
  private fun dot(x: Double, y: Double) = ScreenPoint((x * rig.display.screenWidth).toInt(), (y * rig.display.screenHeight).toInt())
  private fun pen(color: String, vararg points: InkPoint) = SkydiveInk.Mark(points.toList(), 5f, color)
  private fun label(text: String, at: InkPoint, color: String = "primary") = SkydiveInk.Mark(listOf(at), 26f, color, text)

  /** The shape QwenTools draws around a control. */
  private fun loop(x: Double, y: Double, rx: Double, ry: Double, color: String) = pen(color, *(0..48).map {
    val a = 2 * PI * it / 48 - PI / 2
    fun bend(v: Double) = sign(v) * abs(v).pow(0.4)
    at(x + rx * bend(cos(a)), y + ry * bend(sin(a)))
  }.toTypedArray())

  @Test fun marksAndTouches() {
    rig.untilAppsAreKnown()
    for (night in listOf("no", "yes")) {
      rig.shell("cmd uimode night $night")
      rig.open("设置")
      rig.untilFront("com.android.settings")
      SystemClock.sleep(1_500)
      val overlay = rig.main { SkydiveInkOverlay(rig.service(), rig.display) }
      try {
        rig.main {
          listOf(
            loop(0.5, 0.30, 0.46, 0.045, "primary"),
            label("在这里改 WiFi", at(0.3, 0.36)),
            pen("green", at(0.1, 0.47), at(0.6, 0.47), at(0.6, 0.53), at(0.1, 0.53), at(0.1, 0.47)),
            pen("yellow", at(0.2, 0.60), at(0.7, 0.60)),
            pen("blue", at(0.75, 0.72), at(0.80, 0.69), at(0.85, 0.72), at(0.9, 0.69)),
            label("第一步", at(0.3, 0.68), "green"),
            label("这一项会关掉所有通知，包括闹钟以外的提醒。\n要先看看里面有哪些应用吗？我可以一个个念给你听。", at(0.3, 0.685)),
            label("Battery saver", at(0.1, 0.9), "blue"),
          ).forEach(overlay::apply)
        }
        rig.shot("marks-$night")
        rig.main { overlay.clearMarks() }
        rig.main { overlay.showInput(InputVisual.Swipe(dot(0.5, 0.75), dot(0.5, 0.35), 1_800)); overlay.showInput(InputVisual.Tap(dot(0.2, 0.6), longPress = true)) }
        SystemClock.sleep(650)
        // Taps begun one after another show every stage in a single picture.
        for (i in 0..4) { rig.main { overlay.showInput(InputVisual.Tap(dot(0.15 + 0.17 * i, 0.22))) }; SystemClock.sleep(70) }
        rig.shot("touches-$night", settle = 0)
      } finally {
        rig.main { overlay.close() }
      }
    }
  }
}
