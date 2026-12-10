// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import org.agentos.agent.home.fusion.ask.SideKeyHold.Effect
import org.agentos.agent.home.fusion.ask.SideKeyHold.Event
import org.agentos.agent.home.fusion.ask.SideKeyHold.Phase
import org.agentos.agent.home.fusion.core.FusionSnapshot.SideKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-2 DoD: the 300 ms decision and the hold's lifetime (contract §2.7.4, §3.3). */
class SideKeyHoldTest {
  private val wall = 1_765_339_440_000L
  private val params = SideKeyHold.Params(hold = true, decideMs = 300, maxMs = 60_000)

  /** The key went down [msBeforeOpen] before the bar opened (the long press) and is still down. */
  private fun held(msBeforeOpen: Long = 700, edge: Long = 11) = SideKey(down = true, downAt = wall - msBeforeOpen, upAt = 0, edge = edge)
  private fun released(at: Long, downAt: Long = wall - 700, edge: Long = 12) = SideKey(down = false, downAt = downAt, upAt = at, edge = edge)

  private fun opened(key: SideKey?, p: SideKeyHold.Params = params): Pair<SideKeyHold, List<Effect>> {
    val h = SideKeyHold()
    return h to h.on(Event.Open("inv-1", nowElapsed = 1_000, nowWall = wall, key = key, params = p))
  }

  @Test fun releasedBeforeTheInvocationIsText() {
    val (h, effects) = opened(released(at = wall - 200))
    assertEquals(Phase.Text, h.state.phase)
    assertTrue(effects.isEmpty())
  }

  @Test fun releasedOneMillisecondBeforeTheDecisionIsText() {
    val (h, effects) = opened(held())
    assertEquals(listOf(Effect.Schedule(1_300)), effects)
    assertTrue(h.on(Event.Tick(1_200)).isEmpty())
    assertTrue(h.on(Event.Key(released(at = wall + 299), 1_299)).isEmpty())
    assertEquals(Phase.Text, h.state.phase)
    assertTrue("a later tick never starts voice", h.on(Event.Tick(1_300)).isEmpty())
  }

  @Test fun heldAtTheDecisionStartsVoiceAndTheReleaseFinishesIt() {
    val (h, _) = opened(held())
    assertEquals(listOf(Effect.StartVoice, Effect.Schedule(1_300 + 60_000)), h.on(Event.Tick(1_300)))
    assertEquals(Phase.Holding, h.state.phase)
    assertEquals(listOf(Effect.FinishVoice("released")), h.on(Event.Key(released(at = wall + 2_000), 3_000)))
    assertEquals(Phase.Done, h.state.phase)
    assertEquals("released", h.state.ended)
  }

  @Test fun neverReleasedEndsAfterSixtySeconds() {
    val (h, _) = opened(held())
    h.on(Event.Tick(1_300))
    assertTrue(h.on(Event.Tick(1_300 + 59_999)).isEmpty())
    assertEquals(listOf(Effect.FinishVoice("forced")), h.on(Event.Tick(1_300 + 60_000)))
    assertTrue("a release after the forced end changes nothing", h.on(Event.Key(released(at = wall + 61_000), 62_000)).isEmpty())
  }

  @Test fun screenOffWhileDecidingStartsNothing() {
    val (h, _) = opened(held())
    assertTrue(h.on(Event.Interrupted).isEmpty())
    assertEquals(Phase.Done, h.state.phase)
    assertTrue(h.on(Event.Tick(1_300)).isEmpty())
  }

  @Test fun screenOffWhileHoldingCancels() {
    val (h, _) = opened(held())
    h.on(Event.Tick(1_300))
    assertEquals(listOf(Effect.CancelVoice), h.on(Event.Interrupted))
    assertTrue(h.on(Event.Key(released(at = wall + 2_000), 3_000)).isEmpty())
  }

  @Test fun olderAndRepeatedEdgesChangeNothing() {
    val (h, _) = opened(held(edge = 11))
    h.on(Event.Tick(1_300))
    // A stale snapshot (lower edge) that says "released" must not finish the hold.
    assertTrue(h.on(Event.Key(released(at = wall - 5_000, downAt = wall - 6_000, edge = 9), 1_400)).isEmpty())
    // The same snapshot again.
    assertTrue(h.on(Event.Key(held(edge = 11), 1_500)).isEmpty())
    assertEquals(Phase.Holding, h.state.phase)
    val release = released(at = wall + 1_000, edge = 12)
    assertEquals(listOf(Effect.FinishVoice("released")), h.on(Event.Key(release, 2_000)))
    assertTrue("a repeated release never finishes twice", h.on(Event.Key(release, 2_100)).isEmpty())
    assertTrue(h.on(Event.Key(release.copy(edge = 13), 2_200)).isEmpty())
  }

  @Test fun aPressFromLongAgoIsNotThisInvocation() {
    // down for 6 s before the bar opened: a key held since before this long press (or a missed release).
    val (h, effects) = opened(held(msBeforeOpen = 6_000))
    assertEquals(Phase.Text, h.state.phase)
    assertTrue(effects.isEmpty())
  }

  @Test fun anUnreadableKeyIsReleased() {
    val (none, effects) = opened(null)
    assertEquals(Phase.Text, none.state.phase)
    assertTrue(effects.isEmpty())
    val (h, _) = opened(held())
    h.on(Event.Tick(1_300))
    assertEquals("the watch lost the device while held: cancel, never send half-said", listOf(Effect.CancelVoice),
      h.on(Event.Key(null, 2_000)))
    assertEquals(Phase.Done, h.state.phase)
    assertEquals("unreadable", h.state.ended)
    // The key coming back (with a release) after the cancel finishes nothing.
    assertTrue(h.on(Event.Key(released(at = wall + 1_200, edge = 13), 2_200)).isEmpty())
    val (deciding, _) = opened(held())
    assertTrue(deciding.on(Event.Key(null, 1_100)).isEmpty())
    assertEquals(Phase.Text, deciding.state.phase)
  }

  @Test fun holdOffInPolicyIsText() {
    val (h, effects) = opened(held(), params.copy(hold = false))
    assertEquals(Phase.Text, h.state.phase)
    assertTrue(effects.isEmpty())
  }

  @Test fun theSameInvocationNeverOpensTwice() {
    val (h, _) = opened(held())
    h.on(Event.Tick(1_300))
    // Activity recreated / onNewIntent: the bar opens again for the same invocation.
    assertTrue(h.on(Event.Open("inv-1", 1_400, wall + 400, held(), params)).isEmpty())
    assertEquals(Phase.Holding, h.state.phase)
    // A new invocation while an old hold runs cancels the old recording first.
    val next = h.on(Event.Open("inv-2", 5_000, wall + 4_000, held(msBeforeOpen = 600, edge = 20).copy(downAt = wall + 3_400), params))
    assertEquals(Effect.CancelVoice, next.first())
    assertEquals(Phase.Deciding, h.state.phase)
  }

  @Test fun voiceEndingOnItsOwnLeavesNothingToFinish() {
    val (h, _) = opened(held())
    h.on(Event.Tick(1_300))
    assertTrue(h.on(Event.VoiceEnded).isEmpty())
    assertTrue(h.on(Event.Key(released(at = wall + 2_000), 3_000)).isEmpty())
  }

  @Test fun aReleaseEdgeDuringTheDecisionWins() {
    val (h, _) = opened(held())
    // Feed delivers the release before the decision tick.
    assertTrue(h.on(Event.Key(released(at = wall + 100), 1_100)).isEmpty())
    assertEquals(Phase.Text, h.state.phase)
    // A fresh press afterwards (user pressed again) is not this bar's hold either: the decision is over.
    assertTrue(h.on(Event.Key(SideKey(true, wall + 250, wall + 100, 13), 1_250)).isEmpty())
    assertTrue(h.on(Event.Tick(1_300)).isEmpty())
    assertEquals(Phase.Text, h.state.phase)
  }
}
