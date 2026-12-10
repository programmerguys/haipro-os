// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import kotlin.random.Random
import org.agentos.agent.home.fusion.field.DraftController.Anchor
import org.agentos.agent.home.fusion.field.DraftController.Draft
import org.agentos.agent.home.fusion.field.DraftController.Effect
import org.agentos.agent.home.fusion.field.DraftController.Event
import org.agentos.agent.home.fusion.field.DraftController.Last
import org.agentos.agent.home.fusion.field.DraftController.Params
import org.agentos.agent.home.fusion.field.DraftController.Phase
import org.agentos.agent.home.fusion.field.DraftController.Section
import org.agentos.agent.home.fusion.field.DraftController.State
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftControllerTest {
  private val lark = "com.ss.android.lark"
  private val params = Params()
  private val t0 = 1_765_339_440_000L
  private val anchor = Anchor(fieldTop = 2210, imeTop = -1, screenHeight = 2424, error = null, at = t0 + 900)

  private fun draft(id: String = "fd-1", state: String = "proposed", pkg: String = lark, invocationAt: Long = t0,
                    createdAt: Long = t0 + 500, anchor: Anchor? = this.anchor, supersedes: String? = null, conversation: String = "conv-1",
                    error: String? = null, copied: Boolean = false) =
    Draft(id, conversation, state, "可以，周五前给到。", "飞书", pkg, error, copied, supersedes, invocationAt, createdAt, anchor)

  private fun section(current: Draft? = draft(), parked: List<Draft> = emptyList(), last: Last? = null, foreground: String? = lark) =
    Section(current, parked, last, foreground)

  private class Run(var state: State = State(), val effects: MutableList<Effect> = ArrayList())

  private fun Run.on(event: Event, now: Long, p: Params = params): Run {
    val (next, out) = DraftController.reduce(state, event, now, p)
    state = next
    effects += out
    return this
  }

  @Test fun popsAsTheAnswerWhenTheTargetIsInFront() {
    val r = Run().on(Event.Feed(section()), t0 + 1_000)
    val card = r.state.card!!
    assertEquals("fd-1", card.draft.id)
    assertEquals(Phase.Proposed, card.phase)
    assertTrue("a pop writes nothing", r.effects.none { it is Effect.Insert })
  }

  @Test fun waitsForTheProbeThenFallsBack() {
    val r = Run().on(Event.Feed(section(draft(anchor = null))), t0 + 600)
    assertNull("no anchor yet: wait", r.state.card)
    r.on(Event.Tick, t0 + 600 + DraftController.ANCHOR_WAIT_MS)
    assertNotNull("after the wait the fallback spot is used", r.state.card)
  }

  @Test fun neverPopsInAnotherAppLateOrAtAGoneTarget() {
    for ((why, s) in listOf(
      "another app in front" to section(foreground = "com.tencent.mm"),
      "more than 5 min after the invocation" to section(draft(invocationAt = t0 - DraftController.POP_WINDOW_MS - 1)),
      "the probe found the field gone" to section(draft(anchor = anchor.copy(error = "FIELD_TARGET_CHANGED"))),
    )) {
      val r = Run().on(Event.Feed(s), t0 + 1_000)
      assertNull(why, r.state.card)
      assertEquals(why, listOf(Effect.Park("fd-1", 10)), r.effects)
      r.on(Event.Feed(s.copy(foreground = lark)), t0 + 2_000)
      assertNull("$why: a settled draft never pops by itself later", r.state.card)
    }
  }

  @Test fun oneTapInsertsOnceWithThePolicyMode() {
    val r = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.TapInsert, t0 + 3_000, Params(insertMode = "setText"))
    assertEquals(listOf(Effect.Insert("fd-1", "setText")), r.effects)
    assertEquals(Phase.Inserting, r.state.card!!.phase)
    r.on(Event.TapInsert, t0 + 3_100).on(Event.TapRewrite, t0 + 3_200).on(Event.Swipe, t0 + 3_300)
    assertEquals("busy: no second insert, no rewrite, no dismiss", 1, r.effects.size)
    r.on(Event.Feed(section(current = null, last = Last("fd-1", "inserted", null, false))), t0 + 4_500)
    assertNull(r.state.card)
    assertEquals(Effect.Hint(inserted = true), r.effects.last())
  }

  @Test fun failureStaysOnTheCardAndRetryInsertsAgain() {
    val r = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.TapInsert, t0 + 2_000)
    r.on(Event.Feed(section(draft(state = "failed", error = "FIELD_COPIED", copied = true))), t0 + 3_000)
    val card = r.state.card!!
    assertEquals(Phase.Failed, card.phase)
    assertTrue(card.copied)
    assertEquals(DraftController.Reason.Copied, DraftController.reason(card.error, card.copied))
    r.on(Event.TapInsert, t0 + 4_000)
    assertEquals(2, r.effects.count { it is Effect.Insert })
  }

  @Test fun refusedAndTimedOutInsertsBecomeFailures() {
    val r = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.TapInsert, t0 + 2_000)
    r.on(Event.Refused("fd-1", "FIELD_HELPER_BUSY"), t0 + 2_100)
    assertEquals(Phase.Failed, r.state.card!!.phase)
    assertEquals(DraftController.Reason.Busy, DraftController.reason(r.state.card!!.error, false))
    r.on(Event.TapInsert, t0 + 3_000).on(Event.Tick, t0 + 3_000 + DraftController.INSERT_WAIT_MS)
    assertEquals("FIELD_TIMEOUT", r.state.card!!.error)
    r.on(Event.Refused("fd-other", "X"), t0 + 20_000)
    assertEquals("a refusal for another draft is ignored", "FIELD_TIMEOUT", r.state.card!!.error)
  }

  @Test fun rewriteReplacesInPlace() {
    val r = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.TapRewrite, t0 + 2_000)
    assertEquals(listOf(Effect.Rewrite("fd-1")), r.effects)
    assertEquals(Phase.Rewriting, r.state.card!!.phase)
    val shownAt = r.state.card!!.shownAt
    r.on(Event.Feed(section(draft(id = "fd-2", supersedes = "fd-1", createdAt = t0 + 9_000))), t0 + 9_000)
    val card = r.state.card!!
    assertEquals("fd-2", card.draft.id)
    assertEquals(Phase.Proposed, card.phase)
    assertEquals("no new pop: same card", shownAt, card.shownAt)
    assertTrue(r.effects.none { it is Effect.Park })
    // The broker's 30 s rewrite timeout comes back as proposed with an error line.
    val t = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.TapRewrite, t0 + 2_000)
    t.on(Event.Feed(section(draft(error = "FIELD_REWRITE_TIMEOUT"))), t0 + 33_000)
    assertEquals(Phase.Proposed, t.state.card!!.phase)
    assertEquals(DraftController.Reason.RewriteTimeout, DraftController.reason(t.state.card!!.error, false))
    // Without a conversation there is nothing to ask again.
    val n = Run().on(Event.Feed(section(draft(conversation = ""))), t0 + 1_000).on(Event.TapRewrite, t0 + 2_000)
    assertTrue(n.effects.isEmpty())
  }

  @Test fun leavesAndParksOnSwipeLeavingTheAppOrIdle() {
    val swipe = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.Swipe, t0 + 2_000)
    assertNull(swipe.state.card)
    assertEquals(listOf(Effect.Park("fd-1", 10)), swipe.effects)
    val away = Run().on(Event.Feed(section()), t0 + 1_000).on(Event.Feed(section(foreground = "com.tencent.mm")), t0 + 5_000)
    assertNull(away.state.card)
    assertEquals(listOf(Effect.Park("fd-1", 10)), away.effects)
    val idle = Run().on(Event.Feed(section()), t0 + 1_000)
    idle.on(Event.Touch, t0 + 60_000).on(Event.Tick, t0 + 1_000 + params.idleDismissMs)
    assertNotNull("a touch restarts the idle clock", idle.state.card)
    idle.on(Event.Tick, t0 + 60_000 + params.idleDismissMs)
    assertNull(idle.state.card)
    assertEquals(listOf(Effect.Park("fd-1", 10)), idle.effects)
    val noIdle = Run().on(Event.Feed(section()), t0 + 1_000)
    noIdle.on(Event.Tick, t0 + 10 * params.idleDismissMs, Params(idleDismissMs = 0))
    assertNotNull("idleDismissMs 0 turns the idle dismissal off", noIdle.state.card)
  }

  @Test fun theUserCanCallAParkedDraftBack() {
    val parked = draft(state = "parked", anchor = anchor.copy(at = t0))
    val r = Run().on(Event.Feed(section(current = null, parked = listOf(parked))), t0 + 60_000)
    assertNull(r.state.card)
    r.on(Event.Armed(lark), t0 + 61_000)
    assertEquals(listOf(Effect.Probe("fd-1")), r.effects)
    assertNull("waits for a fresh probe", r.state.card)
    r.on(Event.Feed(section(current = null, parked = listOf(parked.copy(anchor = anchor.copy(at = t0 + 61_500))))), t0 + 61_600)
    assertEquals("fd-1", r.state.card!!.draft.id)
    val gone = Run().on(Event.Feed(section(current = null, parked = listOf(parked))), t0 + 60_000).on(Event.Armed(lark), t0 + 61_000)
    gone.on(Event.Feed(section(current = null, parked = listOf(parked.copy(anchor = anchor.copy(error = "FIELD_TARGET_CHANGED", at = t0 + 61_500))))), t0 + 61_600)
    assertNull("the field is gone: no card", gone.state.card)
  }

  @Test fun newestDraftWinsAcrossConversations() {
    val r = Run().on(Event.Feed(section()), t0 + 1_000)
    r.on(Event.Feed(section(draft(id = "fd-9", conversation = "conv-2", createdAt = t0 + 5_000))), t0 + 5_000)
    // fd-1 is no longer the current one in the broker: the card leaves; fd-9 pops as the newer answer.
    assertEquals("fd-9", r.state.card!!.draft.id)
  }

  /**
   * Red line R7 on the Home side: across 10 000 random event sequences an Insert effect only ever follows a tap,
   * never more than one per tap, and there is never more than one card.
   */
  @Test fun insertOnlyEverFollowsATap() {
    val random = Random(20261210)
    repeat(10_000) {
      val r = Run()
      var now = t0
      var taps = 0
      repeat(40) {
        now += random.nextLong(10, 30_000)
        val fg = if (random.nextInt(4) == 0) "com.tencent.mm" else lark
        val id = "fd-${random.nextInt(3)}"
        val event = when (random.nextInt(9)) {
          0 -> Event.Feed(section(draft(id = id, invocationAt = now - random.nextLong(0, 400_000), createdAt = now - 2_000), foreground = fg))
          1 -> Event.Feed(section(draft(id = id, state = listOf("failed", "inserting", "rewriting").random(random), createdAt = now - 2_000), foreground = fg))
          2 -> Event.Feed(section(current = null, last = Last(id, "inserted", null, false), foreground = fg))
          3 -> { taps++; Event.TapInsert }
          4 -> Event.TapRewrite
          5 -> Event.Swipe
          6 -> Event.Tick
          7 -> Event.Armed(lark)
          else -> Event.Refused(id, "FIELD_HELPER_BUSY")
        }
        r.on(event, now)
      }
      assertTrue(r.effects.count { it is Effect.Insert } <= taps)
    }
  }

  @Test fun parsesTheFeedSection() {
    assertEquals(Section.EMPTY, DraftController.parse(null))
    assertEquals(Section.EMPTY, DraftController.parse("garbage"))
    val json = JSONObject("""{"current":{"draftId":"fd-1","conversationId":"c","state":"proposed","text":"好","chars":1,
      "target":{"app":"飞书","pkg":"$lark","title":"Ricky","label":""},"createdAt":5,"updatedAt":5,"invocationAt":4,
      "supersedes":null,"error":null,"copied":false,"mode":null,"anchor":{"fieldTop":2210,"imeTop":1500,"screenHeight":2424,"error":null,"at":6},
      "parkedUntil":0},"parked":[{"draftId":"fd-0","text":"x","target":{"pkg":"$lark"}},{"bad":1}],
      "last":{"draftId":"fd-0","state":"parked","error":null,"copied":false,"updatedAt":3},"foreground":"$lark","foregroundAt":2,"futureKey":true}""")
    val s = DraftController.parse(json)
    assertEquals("fd-1", s.current!!.id)
    assertEquals(1500, s.current!!.anchor!!.imeTop)
    assertNull(s.current!!.supersedes)
    assertEquals(1, s.parked.size)
    assertEquals(lark, s.foreground)
    assertEquals("parked", s.last!!.state)
  }

  @Test fun geometry() {
    val d = 2.625f
    val h = 2424
    assertEquals("12 dp above the field", 2210 - 31, DraftGeometry.cardBottom(anchor, h, d))
    assertEquals("the keyboard is higher: above it", 1500 - 31, DraftGeometry.cardBottom(anchor.copy(imeTop = 1500), h, d))
    assertEquals("no probe: half the screen", h / 2, DraftGeometry.cardBottom(null, h, d))
    assertEquals(h / 2, DraftGeometry.cardBottom(anchor.copy(fieldTop = -1), h, d))
    assertEquals(h - 2179 - 26, DraftGeometry.windowY(2179, h, d))
  }

  @Test fun reasons() {
    assertNull(DraftController.reason(null, false))
    assertEquals(DraftController.Reason.TargetChanged, DraftController.reason("FIELD_TARGET_CHANGED", false))
    assertEquals(DraftController.Reason.Ambiguous, DraftController.reason("FIELD_AMBIGUOUS", false))
    assertEquals(DraftController.Reason.Readback, DraftController.reason("FIELD_READBACK_UNVERIFIED", false))
    assertEquals(DraftController.Reason.NotWritable, DraftController.reason("FIELD_NOT_WRITABLE", false))
    assertEquals(DraftController.Reason.Copied, DraftController.reason("FIELD_NOT_WRITABLE", true))
    assertEquals(DraftController.Reason.Other, DraftController.reason("SOMETHING_NEW", false))
    assertFalse(DraftController.reason("FIELD_TIMEOUT", false) == DraftController.Reason.Other)
  }
}
