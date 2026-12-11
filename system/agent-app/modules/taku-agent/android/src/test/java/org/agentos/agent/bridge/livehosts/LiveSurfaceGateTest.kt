package org.agentos.agent.bridge.livehosts

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveSurfaceGateTest {
  private lateinit var dir: File
  private var now = 1_000L
  private fun gate(surface: String = LiveSurfaceGate.LOCK_CANVAS) = LiveSurfaceGate(dir, surface) { now }
  private fun optIn() { File(dir, LiveSurfaceGate.MASTER_FLAG).apply { writeText(""); setLastModified(now) } }

  @Before fun setUp() { dir = Files.createTempDirectory("gate").toFile() }

  @Test fun withoutTheMasterSwitchNothingOpensAndNothingIsWritten() {
    val decision = gate().begin()
    assertFalse(decision.live)
    assertEquals("off", decision.reason)
    assertEquals(emptyList<String>(), dir.list()!!.toList())
    assertEquals("off", gate().slotState())
  }

  @Test fun anOpenIsArmedUntilItsFirstFrame() {
    optIn()
    assertTrue(gate().begin().live)
    assertEquals(now, gate().state().armedAt)
    assertEquals("trial", gate().slotState())
    gate().ready()
    assertEquals(LiveSurfaceGate.State(), gate().state())
    assertEquals("live", gate().slotState())
  }

  @Test fun twoOpensWithoutAFirstFrameTripTheBreaker() {
    optIn()
    now = 2_000
    assertTrue(gate().begin().live)
    assertTrue(gate().begin().live) // the first one never reported: one strike
    assertEquals(1, gate().state().strikes)
    val third = gate().begin() // the second one never reported either: tripped
    assertFalse(third.live)
    assertTrue(third.reason, third.reason.startsWith("tripped:no-first-frame"))
    assertEquals("native", gate().slotState())
  }

  @Test fun timeoutsStrikeAndADismissalBeforeTheFirstFrameDoesNot() {
    optIn()
    now = 2_000
    gate().begin(); gate().disarm()
    assertEquals(0, gate().state().strikes)
    gate().begin(); gate().timedOut()
    assertEquals(1, gate().state().strikes)
    gate().begin(); gate().timedOut()
    assertTrue(gate().state().tripped)
    assertFalse(gate().begin().live)
  }

  @Test fun anExplicitFallbackTripsAtOnceAndTouchingTheSwitchReArms() {
    optIn()
    now = 2_000
    gate().begin()
    gate().trip("js:render-error")
    assertFalse(gate().decide().live)
    assertEquals("js:render-error", gate().state().reason)
    now = 3_000
    optIn() // touched after the trip
    val decision = gate().begin()
    assertTrue(decision.live)
    assertEquals(0, gate().state().strikes)
  }

  @Test fun aPerSurfaceOptOutKeepsOnlyThatSurfaceNative() {
    optIn()
    File(dir, "live_lock_canvas_off").writeText("")
    assertEquals("surface-off", gate(LiveSurfaceGate.LOCK_CANVAS).begin().reason)
    assertTrue(gate(LiveSurfaceGate.SYS_APPS).begin().live)
    // Home's desktop never read a per-surface opt-out; its slot follows the master switch and its own breaker only.
    File(dir, "live_home_off").writeText("")
    assertEquals("live", gate(LiveSurfaceGate.HOME).slotState())
  }

  @Test fun theStateFileHasHomeBreakerShapeAndName() {
    optIn()
    now = 5_000
    gate(LiveSurfaceGate.HOME).trip("golden:user")
    val json = JSONObject(File(dir, "live_home_breaker.json").readText())
    assertEquals(setOf("strikes", "armedAt", "trippedAt", "reason"), json.keys().asSequence().toSet())
    assertEquals(5_000L, json.getLong("trippedAt"))
  }

  @Test fun aCorruptStateFileReadsAsClean() {
    optIn()
    File(dir, "live_sys_apps_breaker.json").writeText("{not json")
    assertEquals(LiveSurfaceGate.State(), gate(LiveSurfaceGate.SYS_APPS).state())
    assertTrue(gate(LiveSurfaceGate.SYS_APPS).begin().live)
  }

  @Test(expected = IllegalArgumentException::class) fun surfaceNamesCannotNameOtherFiles() {
    LiveSurfaceGate(dir, "../home")
  }

  @Test fun theOnDemandWatchdogIsOneAndAHalfSeconds() {
    assertEquals(1_500L, LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS)
    assertEquals("live_home_surface", LiveSurfaceGate.MASTER_FLAG)
  }

  @Test fun slotsListEverySurfaceAndGoldenFallbackTripsAndCloses() {
    optIn()
    now = 2_000
    gate(LiveSurfaceGate.SYS_APPS).begin()
    val slots = LiveSlots.list(dir, "a17abddd1234")
    assertEquals(listOf("home", "control-center", "lock-canvas", "sys-apps"), (0 until slots.length()).map { slots.getJSONObject(it).getString("id") })
    val sys = slots.getJSONObject(3)
    assertEquals("trial", sys.getString("state"))
    assertEquals("a17abddd1234", sys.getString("bundle"))

    val closed = mutableListOf<String>()
    val fellBack = mutableListOf<String>()
    val closer: (String) -> Unit = { closed += it }
    LiveSlots.registerCloser(LiveSurfaceGate.CONTROL_CENTER, closer)
    try {
      assertEquals("SLOT_UNKNOWN", LiveSlots.goldenFallback(dir, "../all", "user") { s, _ -> fellBack += s }.getString("error"))
      assertTrue(LiveSlots.goldenFallback(dir, "control-center", "user") { s, _ -> fellBack += s }.getBoolean("ok"))
      assertEquals(listOf("golden:user"), closed)
      assertTrue(gate(LiveSurfaceGate.CONTROL_CENTER).state().tripped)
      assertFalse(gate(LiveSurfaceGate.LOCK_CANVAS).state().tripped)
      assertTrue(LiveSlots.goldenFallback(dir, LiveSlots.ALL, "user") { s, _ -> fellBack += s }.getBoolean("ok"))
      for (slot in LiveSlots.SLOTS) assertTrue(slot.id, gate(slot.surface).state().tripped)
      assertEquals(listOf(LiveSurfaceGate.CONTROL_CENTER, LiveSurfaceGate.HOME, LiveSurfaceGate.CONTROL_CENTER, LiveSurfaceGate.LOCK_CANVAS, LiveSurfaceGate.SYS_APPS), fellBack)
      val after = LiveSlots.list(dir, "abc")
      for (i in 0 until after.length()) {
        assertEquals("native", after.getJSONObject(i).getString("state"))
        assertTrue(after.getJSONObject(i).isNull("bundle"))
      }
    } finally {
      LiveSlots.unregisterCloser(LiveSurfaceGate.CONTROL_CENTER, closer)
    }
  }
}
