package org.agentos.agent.bridge.liveshell.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchableRegionControllerTest {
  private var now = 10_000L
  private var screen = TouchableRegionController.Screen(1080, 2400, 2f)
  private val plans = mutableListOf<TouchPlan>()
  private val controller = TouchableRegionController(clock = { now }, screen = { screen }, onPlan = { plans += it })

  private fun rect(id: String, x: Number, y: Number, w: Number, h: Number): Map<String, Any?> =
    mapOf("id" to id, "x" to x, "y" to y, "w" to w, "h" to h)

  private fun passing(): Boolean = controller.current is TouchPlan.PassThrough
  private fun reason(): String = (controller.current as TouchPlan.PassThrough).reason

  @Test fun `it starts passing every touch through`() {
    assertTrue(passing())
    assertFalse(controller.accepts(10f, 10f))
    assertNull(controller.nextDeadline())
    assertEquals("passThrough", controller.status()["mode"])
  }

  @Test fun `a claim converts dp to px, clips to the screen and takes touches only inside`() {
    val answer = controller.setRegions(listOf(rect("panel", 0, 0, 540, 300), rect("chip", 500, 1100, 100, 100)))
    assertTrue(answer.ok)
    assertEquals(2, answer.regions)
    val plan = controller.current as TouchPlan.Regions
    // 540 dp × 2 = 1080 px; the chip's 600 dp right edge (1200 px) clips to the 1080 px screen; bottom 1200 dp → 2400.
    assertEquals(listOf(PxRect(0, 0, 1080, 600), PxRect(1000, 2200, 1080, 2400)), plan.rects)
    assertTrue(controller.accepts(100f, 100f))
    assertFalse(controller.accepts(100f, 700f))
    assertTrue(controller.accepts(1050f, 2300f))
    assertEquals(listOf<TouchPlan>(plan), plans)
  }

  @Test fun `an empty list and a fully off-screen list release`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    assertTrue(controller.setRegions(emptyList<Any?>()).ok)
    assertTrue(passing())
    assertEquals(TouchableRegionController.REASON_EMPTY, reason())
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    assertTrue(controller.setRegions(listOf(rect("gone", 0, 5000, 10, 10))).ok)
    assertTrue(passing())
  }

  @Test fun `one bad rectangle releases everything instead of half applying`() {
    val bad = listOf<List<Any?>>(
      listOf(rect("a", 0, 0, 10, 10), rect("b", 0, 0, 0, 10)),
      listOf(rect("a", 0, 0, 10, 10), rect("b", Double.NaN, 0, 10, 10)),
      listOf(rect("a", 0, 0, 10, 10), rect("b", 0, 0, -5, 10)),
      listOf(rect("a", 0, 0, 10, 10), mapOf("id" to "b", "x" to "0", "y" to 0, "w" to 1, "h" to 1)),
      listOf(rect("a", 0, 0, 10, 10), rect("a", 20, 20, 10, 10)),
      listOf(rect("", 0, 0, 10, 10)),
      listOf(rect("a", 0, 0, 10, 10), "not a map"),
      listOf(rect("x".repeat(65), 0, 0, 10, 10)),
    )
    for (input in bad) {
      controller.setRegions(listOf(rect("ok", 0, 0, 10, 10)))
      val answer = controller.setRegions(input)
      assertFalse(input.toString(), answer.ok)
      assertTrue(input.toString(), passing())
      assertTrue(reason(), reason().startsWith(TouchableRegionController.REASON_REJECTED))
    }
    assertEquals(TouchableRegionController.REGION_BAD_INPUT, controller.setRegions(null).code)
    assertEquals(TouchableRegionController.REGION_TOO_MANY,
      controller.setRegions((0..TouchableRegionController.MAX_REGIONS).map { rect("r$it", it, 0, 1, 1) }).code)
  }

  @Test fun `bad leases and an unreadable screen release`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    assertEquals(TouchableRegionController.REGION_BAD_LEASE, controller.setRegions(listOf(rect("a", 0, 0, 10, 10)), 10.0).code)
    assertTrue(passing())
    assertEquals(TouchableRegionController.REGION_BAD_LEASE, controller.setRegions(listOf(rect("a", 0, 0, 10, 10)), Double.NaN).code)
    screen = TouchableRegionController.Screen(0, 0, 2f)
    assertEquals(TouchableRegionController.REGION_NO_SCREEN, controller.setRegions(listOf(rect("a", 0, 0, 10, 10))).code)
    assertTrue(passing())
  }

  @Test fun `the lease is capped and runs out without JS - the watchdog releases`() {
    val answer = controller.setRegions(listOf(rect("a", 0, 0, 10, 10)), 60_000.0)
    assertEquals(TouchableRegionController.MAX_LEASE_MS, answer.leaseMs)
    assertEquals(now + TouchableRegionController.MAX_LEASE_MS, controller.nextDeadline())
    now += TouchableRegionController.MAX_LEASE_MS - 1
    assertFalse(controller.expireIfDue())
    assertTrue(controller.accepts(1f, 1f))
    now += 1
    assertTrue(controller.expireIfDue())
    assertTrue(passing())
    assertEquals(TouchableRegionController.REASON_LEASE, reason())
    assertNull(controller.nextDeadline())
  }

  @Test fun `the touch guard refuses a claim whose lease ran out even before the timer fires`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)), 1_000.0)
    now += 1_000
    assertFalse(controller.accepts(1f, 1f))
    assertTrue(passing())
    assertEquals(TouchableRegionController.REASON_LEASE, reason())
  }

  @Test fun `renew extends a live claim but never resurrects an expired one`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)), 1_000.0)
    now += 900
    assertTrue(controller.renew(1_000.0).ok)
    now += 900
    assertTrue(controller.accepts(1f, 1f))
    now += 100
    val late = controller.renew()
    assertFalse(late.ok)
    assertEquals(TouchableRegionController.REGION_NOT_CLAIMED, late.code)
    assertTrue(passing())
    assertEquals(TouchableRegionController.REGION_NOT_CLAIMED, controller.renew().code)
  }

  @Test fun `a fault releases at once and is counted`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    controller.fault("js:TypeError")
    assertTrue(passing())
    assertEquals("fault:js:TypeError", reason())
    assertEquals(1, controller.status()["faults"])
    assertFalse(controller.accepts(1f, 1f))
  }

  @Test fun `repeated releases notify the window once`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    plans.clear()
    controller.clear()
    controller.clear()
    controller.fault("again")
    assertEquals(1, plans.size)
    assertEquals("fault:again", controller.status()["lastRelease"])
  }

  @Test fun `each claim gets a new generation so a late apply can tell it is stale`() {
    controller.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    val first = (controller.current as TouchPlan.Regions).generation
    controller.setRegions(listOf(rect("a", 0, 0, 20, 20)))
    assertTrue((controller.current as TouchPlan.Regions).generation > first)
  }

  @Test fun `an untrusted window never draws above the occlusion limit`() {
    assertEquals(0.8f, TouchableRegionController.windowAlpha(trusted = false))
    assertEquals(1f, TouchableRegionController.windowAlpha(trusted = true))
  }

  @Test fun `a window that cannot take a region refuses the claim up front and stays pass-through`() {
    var claimable = false
    val gated = TouchableRegionController(clock = { now }, screen = { screen }, canClaim = { claimable })
    val answer = gated.setRegions(listOf(rect("a", 0, 0, 10, 10)))
    assertFalse(answer.ok)
    assertEquals(TouchableRegionController.REGION_UNSUPPORTED, answer.code)
    assertTrue(gated.current is TouchPlan.PassThrough)
    claimable = true
    assertTrue(gated.setRegions(listOf(rect("a", 0, 0, 10, 10))).ok)
    val throwing = TouchableRegionController(clock = { now }, screen = { screen }, canClaim = { throw IllegalStateException() })
    assertEquals(TouchableRegionController.REGION_UNSUPPORTED, throwing.setRegions(listOf(rect("a", 0, 0, 10, 10))).code)
  }
}
