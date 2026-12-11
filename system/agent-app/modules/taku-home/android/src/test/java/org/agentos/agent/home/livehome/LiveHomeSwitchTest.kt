package org.agentos.agent.home.livehome

import org.agentos.agent.home.livehome.LiveHomeSwitch.Mode
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The dual-mode switch: off by default, opt-in by file, and a breaker that holds the golden desktop. */
class LiveHomeSwitchTest {
  private val dir: File = Files.createTempDirectory("live-home-switch").toFile()
  private var now = 1_000_000L
  private val switch = LiveHomeSwitch(dir) { now }
  private val flag = File(dir, LiveHomeSwitch.FLAG_FILE)

  private fun optIn(at: Long = now) { flag.writeText(""); flag.setLastModified(at) }

  @Test fun offByDefaultAndNothingIsWritten() {
    assertEquals(Mode.NATIVE, switch.decide().mode)
    assertEquals(Mode.NATIVE, switch.begin().mode)
    assertEquals(emptyList<String>(), dir.list()!!.toList())
  }

  @Test fun optInGoesLiveAndAFirstFrameKeepsItLive() {
    optIn()
    assertEquals(Mode.LIVE, switch.begin().mode)
    assertTrue(switch.state().armedAt > 0)
    switch.ready()
    assertEquals(LiveHomeSwitch.State(), switch.state())
    repeat(5) { assertEquals(Mode.LIVE, switch.begin().mode); switch.ready() }
  }

  @Test fun twoMountsWithoutAFirstFrameTripToNative() {
    optIn(now - 10)
    assertEquals(Mode.LIVE, switch.begin().mode) // armed, then the process dies
    assertEquals(Mode.LIVE, switch.begin().mode) // strike 1, armed again, dies again
    assertEquals(1, switch.state().strikes)
    val third = switch.begin()                    // strike 2: tripped
    assertEquals(Mode.NATIVE, third.mode)
    assertTrue(third.reason, third.reason.startsWith("tripped:"))
    assertEquals(Mode.NATIVE, switch.begin().mode)
  }

  @Test fun aCleanTeardownBeforeTheFirstFrameIsNotAStrike() {
    optIn()
    switch.begin(); switch.disarm()
    switch.begin(); switch.disarm()
    assertEquals(Mode.LIVE, switch.begin().mode)
    assertEquals(0, switch.state().strikes)
  }

  @Test fun firstFrameTimeoutsCountAsStrikes() {
    optIn(now - 10)
    switch.begin(); switch.timedOut()
    assertFalse(switch.state().tripped)
    assertEquals(Mode.LIVE, switch.begin().mode)
    switch.timedOut()
    assertTrue(switch.state().tripped)
    assertEquals(Mode.NATIVE, switch.begin().mode)
  }

  @Test fun anExplicitFallbackTripsAtOnceAndSurvivesARestart() {
    optIn(now - 10)
    switch.begin(); switch.ready()
    now += 5
    switch.trip("js:user")
    assertEquals(Mode.NATIVE, switch.decide().mode)
    // A new process reads the same file.
    assertEquals(Mode.NATIVE, LiveHomeSwitch(dir) { now }.begin().mode)
    // A late first frame from the dying surface does not clear the trip.
    switch.ready()
    assertTrue(switch.state().tripped)
    assertEquals("js:user", switch.state().reason)
  }

  @Test fun touchingTheSwitchAfterATripReArmsWithACleanCount() {
    optIn(now - 10)
    switch.begin()
    switch.begin()
    switch.begin()
    assertTrue(switch.state().tripped)
    now += 1_000
    optIn(now)
    val decision = switch.begin()
    assertEquals(Mode.LIVE, decision.mode)
    assertFalse(switch.state().tripped)
    assertEquals(0, switch.state().strikes)
  }

  @Test fun deletingTheSwitchIsAlwaysNative() {
    optIn()
    switch.begin(); switch.ready()
    flag.delete()
    assertEquals(Mode.NATIVE, switch.begin().mode)
  }

  @Test fun pureRule() {
    val tripped = LiveHomeSwitch.State(trippedAt = 100, reason = "x")
    assertEquals(Mode.NATIVE, LiveHomeSwitch.decide(false, 0, LiveHomeSwitch.State()).mode)
    assertEquals(Mode.LIVE, LiveHomeSwitch.decide(true, 0, LiveHomeSwitch.State()).mode)
    assertEquals(Mode.NATIVE, LiveHomeSwitch.decide(true, 100, tripped).mode)
    assertEquals(Mode.LIVE, LiveHomeSwitch.decide(true, 101, tripped).mode)
    assertEquals(Mode.NATIVE, LiveHomeSwitch.decide(false, 101, tripped).mode)
  }

  @Test fun aCorruptStateFileReadsAsClean() {
    optIn()
    File(dir, LiveHomeSwitch.STATE_FILE).writeText("garbage")
    assertEquals(LiveHomeSwitch.State(), switch.state())
    assertEquals(Mode.LIVE, switch.begin().mode)
  }
}
