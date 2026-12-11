package org.agentos.agent.bridge.liveshell.overlay

import android.view.MotionEvent
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live island's placement, window-type fallback and compact → expanded → folded touch cycle, on the Pixel 9
 * numbers that failed on the device: 1080 px wide, density 2.625, the status bar window covering `0..173 px`.
 */
class BandPlacementTest {
  private val density = 2.625f
  private val statusBarPx = 173
  private val screenHeightPx = 2424
  private val bandPx = (240 * density).toInt()

  // ---- placement --------------------------------------------------------------------------------------------------

  @Test fun `the band starts at the lowest edge the status bar can reach`() {
    assertEquals(173, BandPlacement.topPx(statusBarInsetPx = 173, cutoutTopPx = 110, statusBarDimenPx = 63))
    assertEquals(140, BandPlacement.topPx(statusBarInsetPx = 0, cutoutTopPx = 140, statusBarDimenPx = 96))
    assertEquals(96, BandPlacement.topPx(statusBarInsetPx = 0, cutoutTopPx = 0, statusBarDimenPx = 96))
    assertEquals(0, BandPlacement.topPx(-1, -5, 0))
  }

  @Test fun `the moved band never runs past the screen`() {
    assertEquals(bandPx, BandPlacement.heightPx(bandPx, statusBarPx, screenHeightPx))
    assertEquals(100, BandPlacement.heightPx(bandPx, 300, 400))
    assertEquals(1, BandPlacement.heightPx(bandPx, 500, 400))
  }

  @Test fun `the capsule lies wholly below the status bar, with its 6 dp gap`() {
    val top = BandPlacement.topPx(statusBarPx, 0, 0)
    // islandModel.ts regionsFor('compact'): y = island.top (6 dp), h = island.compact.height (36 dp), band coordinates.
    val capsule = controller().also { it.setRegions(listOf(capsule())) }.current as TouchPlan.Regions
    val screenTop = top + capsule.rects.single().top
    assertTrue("capsule top $screenTop must be below the status bar's $statusBarPx px", screenTop >= statusBarPx + (6 * density).toInt())
  }

  // ---- window types -----------------------------------------------------------------------------------------------

  @Suppress("DEPRECATION")
  @Test fun `window types fall back from system alert to application overlay, never above the status bar`() {
    assertEquals(listOf(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY), BandPlacement.WINDOW_TYPES)
    val tried = mutableListOf<Int>()
    val type = BandPlacement.firstAccepted(BandPlacement.WINDOW_TYPES) {
      tried += it
      if (it == WindowManager.LayoutParams.TYPE_SYSTEM_ALERT) throw SecurityException("permission denied for window type")
    }
    assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, type)
    assertEquals(BandPlacement.WINDOW_TYPES, tried)
    assertEquals(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT, BandPlacement.firstAccepted(BandPlacement.WINDOW_TYPES) {})
    assertNull(BandPlacement.firstAccepted(BandPlacement.WINDOW_TYPES) { throw IllegalStateException("bad token") })
  }

  // ---- touch: compact → expanded → folded -------------------------------------------------------------------------

  private fun rect(id: String, x: Number, y: Number, w: Number, h: Number): Map<String, Any?> =
    mapOf("id" to id, "x" to x, "y" to y, "w" to w, "h" to h)
  // 412 dp wide screen, 158 dp capsule centred: what regionsFor answers for a flight title.
  private fun capsule() = rect("capsule", 127, 6, 158, 36)
  private fun band() = rect("band", 0, 0, 412, 240)
  private fun controller(onPlan: (TouchPlan) -> Unit = {}) = TouchableRegionController(
    clock = { 1_000L },
    screen = { TouchableRegionController.Screen(1080, BandPlacement.heightPx(bandPx, statusBarPx, screenHeightPx), density) },
    onPlan = onPlan,
  )

  /** Window-local px of a dp point in the band. */
  private fun px(dp: Number) = dp.toFloat() * density

  /** One tap: DOWN then UP at the same point; true when React saw both. */
  private fun TouchGate.tap(x: Float, y: Float) = admit(MotionEvent.ACTION_DOWN, x, y).also { down ->
    assertEquals(down, admit(MotionEvent.ACTION_UP, x, y))
  }

  @Test fun `a compact capsule takes its tap in window coordinates, and passes everything else through`() {
    val controller = controller()
    val gate = TouchGate(controller, releaseOnOutside = true)
    controller.setRegions(listOf(capsule()))
    assertTrue("capsule centre", gate.tap(px(127 + 79), px(6 + 18)))
    assertFalse("beside the capsule goes to the app beneath", gate.tap(px(20), px(20)))
    assertFalse("below the capsule goes to the app beneath", gate.tap(px(206), px(100)))
    // The old guard compared screen coordinates; with the band moved below the status bar that misses the capsule.
    assertFalse(controller.accepts(px(206), px(24) + statusBarPx))
  }

  @Test fun `tap expands, an outside touch folds back to compact, and the capsule opens again`() {
    lateinit var gate: TouchGate
    var expanded = false
    val released = mutableListOf<String>()
    lateinit var controller: TouchableRegionController
    // What LiveIslandRoot + createIslandClaim do on a native release: expanded folds and claims its capsule;
    // compact claims its capsule straight back on `outside`.
    controller = controller { plan ->
      if (plan is TouchPlan.PassThrough) {
        released += plan.reason
        if (plan.reason == OverlayWindowHost.REASON_OUTSIDE) { expanded = false; controller.setRegions(listOf(capsule())) }
      }
    }
    gate = TouchGate(controller, releaseOnOutside = true)
    controller.setRegions(listOf(capsule()))

    repeat(3) { round ->
      assertTrue("round $round: the capsule takes the tap", gate.tap(px(206), px(24)))
      expanded = true
      controller.setRegions(listOf(band()))
      assertTrue("round $round: expanded, a tap beside the card is the island's (it folds in JS)", gate.tap(px(20), px(200)))

      assertFalse("ACTION_OUTSIDE never reaches React", gate.admit(MotionEvent.ACTION_OUTSIDE, 0f, 0f))
      assertFalse("round $round: folded", expanded)
      assertEquals("round $round: only the capsule is claimed again", 1, (controller.current as TouchPlan.Regions).rects.size)
      assertFalse("round $round: compact again, the band below the capsule is the app's", gate.tap(px(20), px(200)))
    }
    assertEquals(List(3) { OverlayWindowHost.REASON_OUTSIDE }, released)
  }

  @Test fun `a gesture that starts outside a claim stays dropped even if it moves into one`() {
    val controller = controller()
    val gate = TouchGate(controller, releaseOnOutside = true)
    controller.setRegions(listOf(capsule()))
    assertFalse(gate.admit(MotionEvent.ACTION_DOWN, px(20), px(20)))
    assertFalse(gate.admit(MotionEvent.ACTION_MOVE, px(206), px(24)))
    assertFalse(gate.admit(MotionEvent.ACTION_UP, px(206), px(24)))
    // And one that started inside keeps its stream until it ends, then the next DOWN is judged afresh.
    assertTrue(gate.admit(MotionEvent.ACTION_DOWN, px(206), px(24)))
    assertTrue(gate.admit(MotionEvent.ACTION_MOVE, px(20), px(20)))
    assertTrue(gate.admit(MotionEvent.ACTION_CANCEL, px(20), px(20)))
    assertFalse(gate.admit(MotionEvent.ACTION_MOVE, px(206), px(24)))
  }

  @Test fun `without releaseOnOutside an outside touch keeps the claim, and an abort ends the gesture`() {
    val controller = controller()
    val gate = TouchGate(controller, releaseOnOutside = false)
    controller.setRegions(listOf(capsule()))
    assertFalse(gate.admit(MotionEvent.ACTION_OUTSIDE, 0f, 0f))
    assertTrue(controller.current is TouchPlan.Regions)
    assertTrue(gate.admit(MotionEvent.ACTION_DOWN, px(206), px(24)))
    gate.abort()
    assertFalse(gate.admit(MotionEvent.ACTION_MOVE, px(206), px(24)))
  }
}
