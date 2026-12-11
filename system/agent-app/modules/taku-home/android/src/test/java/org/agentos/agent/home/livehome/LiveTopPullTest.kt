package org.agentos.agent.home.livehome

import java.io.File
import java.nio.file.Files
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTopPullTest {
  private val pull = LiveTopPull(distancePx = 100f)
  private val band = 300f

  private fun drag(fromX: Float, fromY: Float, steps: List<Pair<Float, Float>>, enabled: Boolean = true): Int {
    pull.down(fromX, fromY, band, enabled)
    return steps.count { (x, y) -> pull.move(x, y) }
  }

  @Test fun aVerticalPullFromTheTopBandFiresOnce() {
    assertEquals(1, drag(500f, 120f, listOf(500f to 160f, 505f to 230f, 510f to 260f, 512f to 400f)))
  }

  @Test fun startsBelowTheBandOrWithTheSwitchOffNeverFire() {
    assertEquals(0, drag(500f, 301f, listOf(500f to 500f, 500f to 700f)))
    assertEquals(0, drag(500f, 100f, listOf(500f to 300f), enabled = false))
  }

  @Test fun sidewaysPageSwipesAndUpwardDragsNeverFire() {
    assertEquals(0, drag(500f, 100f, listOf(600f to 130f, 750f to 180f, 900f to 260f)))
    assertEquals(0, drag(500f, 200f, listOf(500f to 120f, 500f to 400f)))
    // Diagonal: far enough down but not twice as vertical as sideways.
    assertEquals(0, drag(500f, 100f, listOf(570f to 210f)))
  }

  @Test fun aSecondFingerOrTheEndOfTheGestureStopsTracking() {
    pull.down(500f, 100f, band, enabled = true)
    pull.stop()
    assertFalse(pull.move(500f, 400f))
  }

  @Test fun homeAndTheAgentHostsShareTheOptInAndTheBreakerFile() {
    // One switch for the whole live shell, and the system tools' golden fallback trips the desktop through the same
    // file Home's own breaker reads.
    assertEquals(LiveHomeSwitch.FLAG_FILE, LiveSurfaceGate.MASTER_FLAG)
    val dir = Files.createTempDirectory("live").toFile()
    File(dir, LiveHomeSwitch.FLAG_FILE).apply { writeText(""); setLastModified(1_000) }
    assertTrue(LiveHomeSwitch(dir) { 2_000 }.begin().mode == LiveHomeSwitch.Mode.LIVE)
    LiveSurfaceGate(dir, LiveSurfaceGate.HOME) { 3_000 }.trip("golden:user")
    val decision = LiveHomeSwitch(dir) { 4_000 }.decide()
    assertEquals(LiveHomeSwitch.Mode.NATIVE, decision.mode)
    assertEquals("tripped:golden:user", decision.reason)
    assertEquals(LiveHomeSwitch.STATE_FILE, "live_${LiveSurfaceGate.HOME}_breaker.json")
  }
}
