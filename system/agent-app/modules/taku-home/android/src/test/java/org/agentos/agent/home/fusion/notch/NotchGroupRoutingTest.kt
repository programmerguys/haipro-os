// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.fusion.notch.NotchFixtures.WALL
import org.agentos.agent.home.fusion.notch.NotchFixtures.admit
import org.agentos.agent.home.fusion.notch.NotchFixtures.context
import org.agentos.agent.home.fusion.notch.NotchFixtures.snapshot
import org.agentos.agent.home.fusion.notch.NotchFixtures.task
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real reducer and legacy reveal rules, with a synthetic two-member binding. No notifications are sent. */
class NotchGroupRoutingTest {
  private fun lease(): JSONObject = JSONObject().put("groupId", "g").put("generation", 3)
    .put("taskId", "a").put("threadId", "th-a").put("turnId", "turn-a")
    .put("expiresAtMs", WALL + 1000).put("deferDone", true)

  private fun bound(state: String = "done", grant: JSONObject = lease()) =
    task("a", state).put("turnId", "turn-a").put("groupDisposition", grant)

  private fun reduce(s: FusionSnapshot, old: NotchState = NotchState(), elapsed: Long = 0, locked: Boolean = false) =
    FusionNotchReducer.reduce(old, NotchEvent.Feed(s), context(elapsed, locked = locked), admit, NotchParams.DEFAULT)

  @Test fun joinedCompletionIsQuietInBothPathsEvenWhenTheLegacyBreakerWouldPopACard() {
    val feed = snapshot(1, bound())
    val (state, effects) = reduce(feed)
    assertEquals(Presentation.Idle, state.presentation)
    assertTrue("a" in state.settled)
    assertFalse(effects.any { it is Effect.PostLitCapsule || it is Effect.ReportShown || it is Effect.ShowHint })
    assertEquals(FusionSeams.Reveal.Quiet, NotchPart.revealFor(feed, "th-a", "a", "turn-a", WALL, false, false) { "none" })
    val ack = requireNotNull(feed.tasks?.single()?.group(WALL)).receipt()
    assertEquals(3L, ack.getLong("generation"))
    assertEquals("turn-a", ack.getString("turnId"))
  }

  @Test fun noOverreachFromOneGroupToAnotherTaskAndNoSecondAlertAfterUnlock() {
    val (locked, _) = reduce(snapshot(1, bound()), locked = true)
    val (unlocked, _) = reduce(snapshot(2, task("a", "done")), locked, elapsed = 1200)
    assertEquals(Presentation.Idle, unlocked.presentation)
    val (other, _) = reduce(snapshot(3, bound(), task("b", "done")))
    assertEquals("b", (other.presentation as Presentation.Lit).taskId)
  }

  @Test fun staleOrMalformedMembershipNeverSuppressesTheRealAlert() {
    val stale = listOf(lease().put("turnId", "old"), lease().put("threadId", "other"), lease().put("taskId", "z"),
      lease().put("generation", 0), lease().put("generation", "3"), lease().put("expiresAtMs", WALL),
      lease().put("groupId", ""), lease().put("deferDone", false))
    for (grant in stale) {
      val feed = snapshot(1, bound(grant = grant))
      assertNull(feed.tasks?.single()?.group(WALL))
      assertTrue(reduce(feed).first.presentation is Presentation.Lit)
      assertEquals(FusionSeams.Reveal.Card, NotchPart.revealFor(feed, "th-a", "a", "turn-a", WALL, false, false) { "none" })
    }
    val feed = snapshot(1, bound())
    assertEquals(FusionSeams.Reveal.Card, NotchPart.revealFor(feed, "th-a", "a", "later", WALL, false, false) { "none" })
    assertEquals(FusionSeams.Reveal.Card, NotchPart.revealFor(feed, "th-a", null, "turn-a", WALL, false, false) { "none" })
    assertEquals(FusionSeams.Reveal.Card, NotchPart.revealFor(feed, "th-a", "a", "turn-a", WALL + 1000, false, false) { "none" })
  }

  @Test fun aQuestionAndFailureStillBelongToTheirNormalOwner() {
    val needs = snapshot(1, bound("needs"))
    assertTrue(reduce(needs).first.presentation is Presentation.Needs)
    assertEquals(FusionSeams.Reveal.Card, NotchPart.revealFor(needs, "th-a", "a", "turn-a", WALL, true, false) { error("must not evaluate") })
    val failed = snapshot(2, bound("failed"))
    assertTrue(reduce(failed).first.presentation is Presentation.Lit)
    assertEquals(FusionSeams.Reveal.Card, NotchPart.revealFor(failed, "th-a", "a", "turn-a", WALL, false, true) { "none" })
  }
}
