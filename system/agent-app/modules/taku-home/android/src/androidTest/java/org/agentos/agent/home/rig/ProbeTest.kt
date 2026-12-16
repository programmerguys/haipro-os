package org.agentos.agent.home.rig

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.ViewConfiguration
import io.github.colonelpanic8.freefall.control.ScreenPoint
import io.github.colonelpanic8.freefall.control.ScreenPrimitives
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.rig.RigActivity.Page
import org.junit.Rule
import org.junit.Test

/** Measurements, not checks: how Android reacts to gestures that the product does not send yet. Results are in the notes. */
internal class ProbeTest {
  @get:Rule val rig = TakuLiveRig()

  /** Android's ScaleGestureDetector ignores two fingers closer than its minimum span. */
  @Test fun pinchesThatStartAboveTheMinimumSpan() {
    val pad = rig.activity.touch
    val center = rig.center(pad)
    val minimum = ViewConfiguration.get(rig.activity).scaledMinimumScalingSpan
    val inner = minimum + 24
    fun fingers(span: Int) = (span * .35355).toInt()
      .let { ScreenPoint(center.x - it, center.y + it) to ScreenPoint(center.x + it, center.y - it) }
    val seen = mutableListOf("minimum span $minimum px")
    for (outer in listOf(700, 940, 1200)) for (zoomIn in listOf(true, false)) {
      rig.main { pad.zoom = 1f }
      val (startA, startB) = fingers(if (zoomIn) inner else outer)
      val (endA, endB) = fingers(if (zoomIn) outer else inner)
      rig.send(ScreenPrimitives.pinch(startA, endA, startB, endB, 400))
      Thread.sleep(500)
      seen += "${if (zoomIn) "$inner to $outer" else "$outer to $inner"} px: zoom ${rig.main { pad.zoom }}"
    }
    rig.note(seen.joinToString("\n"))
  }

  /** A finger that slows down before it lifts does not fling. ListView needs it to keep moving a little. */
  @Test fun scrollsThatEndWithAHold() {
    rig.show(Page.LIST)
    val list = rig.activity.list
    fun top() = rig.main { list.firstVisiblePosition * list.getChildAt(0).height - list.getChildAt(0).top }
    fun path(from: Float, to: Float) = Path().apply { moveTo(540f, from); lineTo(540f, to) }
    val seen = mutableListOf<String>()
    for (hold in listOf(0L, 60L, 100L, 150L)) for (distance in listOf(700, 1575)) {
      rig.frame()
      val before = top()
      val end = 2000f - distance
      rig.main {
        val service = rig.service()
        val stroke = GestureDescription.StrokeDescription(path(2000f, end), 0, 300, hold > 0)
        service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), object : AccessibilityService.GestureResultCallback() {
          override fun onCompleted(done: GestureDescription) {
            if (hold == 0L) return
            val rest = stroke.continueStroke(path(end, end - 4), 0, hold, false)
            service.dispatchGesture(GestureDescription.Builder().addStroke(rest).build(), null, null)
          }
        }, null)
      }
      Thread.sleep(3_500)
      seen += "hold $hold ms: finger $distance px, list ${top() - before} px"
    }
    rig.note(seen.joinToString("\n"))
  }

  @Test fun mainThreadCostOfOpeningByName() {
    rig.untilAppsAreKnown()
    val seen = mutableListOf("${AppCatalog.get(rig.activity).apps.value.size} apps")
    repeat(3) {
      val start = System.nanoTime()
      rig.open("zzz")
      seen += "${(System.nanoTime() - start) / 1_000} us"
    }
    rig.note(seen.joinToString("\n"))
  }
}
