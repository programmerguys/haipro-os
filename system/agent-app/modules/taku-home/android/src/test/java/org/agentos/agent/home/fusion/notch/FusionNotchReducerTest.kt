// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import kotlin.random.Random
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.fusion.notch.NotchFixtures.WALL
import org.agentos.agent.home.fusion.notch.NotchFixtures.admit
import org.agentos.agent.home.fusion.notch.NotchFixtures.context
import org.agentos.agent.home.fusion.notch.NotchFixtures.needsOf
import org.agentos.agent.home.fusion.notch.NotchFixtures.snapshot
import org.agentos.agent.home.fusion.notch.NotchFixtures.task
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-1 notch state machine (contract §1.4, §2.7): each rule, the deferral, the restart, and four invariants under random events. */
class FusionNotchReducerTest {
  private val params = NotchParams.DEFAULT
  private var state = NotchState()
  private var effects: List<Effect> = emptyList()

  private fun step(event: NotchEvent, ctx: NotchContextSnapshot, admission: (Map<String, Any>) -> String = admit): Presentation {
    val (next, out) = FusionNotchReducer.reduce(state, event, ctx, admission, params)
    state = next
    effects = out
    return next.presentation
  }

  private fun feed(elapsed: Long, vararg tasks: JSONObject, hourUsed: Int = 0, locked: Boolean = false, visible: Set<String> = emptySet(),
    seq: Long = elapsed): Presentation = step(NotchEvent.Feed(snapshot(seq, *tasks, hourUsed = hourUsed)), context(elapsed, locked = locked, visible = visible))

  @Test fun builtinParamsAreTheContractDefaults() {
    assertEquals(NotchParams.DEFAULT, NotchParams.from(NotchFixtures.policy.params(FusionPolicy.NOTCH_PARAMS)))
  }

  // ---- 2.7.1 the line ---------------------------------------------------------------------------------------------

  @Test fun aRunningTaskShowsTheLineOnlyAfterTwentySeconds() {
    assertEquals(Presentation.Idle, feed(0, task("a", "running", startedAt = WALL - 5_000)))
    // 15 s later (wall moves with elapsed in the fixture context) it is 20 s old.
    assertEquals(Presentation.Line(null, false), step(NotchEvent.Tick, context(15_000)))
    assertTrue(effects.contains(Effect.DrawLine))
  }

  @Test fun trackedSkipsTheWaitAndOneTaskWithProgressFollowsIt() {
    assertEquals(Presentation.Line(null, false), feed(0, task("a", "running", startedAt = WALL - 1_000, tracked = true)))
    assertEquals(Presentation.Line(0.5f, false), feed(10, task("a", "running", startedAt = WALL - 30_000, progress = 2 to 4)))
    assertEquals(Presentation.Line(0.08f, false), feed(20, task("a", "running", startedAt = WALL - 30_000, progress = 0 to 9)))
    // Two tasks: the line only says "something runs" — no progress, no count, never thicker.
    assertEquals(Presentation.Line(null, false), feed(30, task("a", "running", progress = 2 to 4), task("b", "running")))
  }

  @Test fun noLineInTheChatWhileLockedOrInImmersiveOrHidden() {
    assertEquals(Presentation.Idle, feed(0, task("a", "running"), visible = setOf("th-a")))
    assertEquals(Presentation.Idle, feed(1, task("a", "running"), locked = true))
    assertEquals(Presentation.Idle, step(NotchEvent.Feed(snapshot(2, task("a", "running"))), context(2, immersive = true)))
    assertEquals(Presentation.Idle, feed(3, task("a", "running", hidden = true)))
    assertEquals(Presentation.Line(null, false), feed(4, task("a", "running")))
    // Entering that conversation: gone at once.
    assertEquals(Presentation.Idle, step(NotchEvent.Context, context(5, visible = setOf("th-a"))))
    assertTrue(effects.contains(Effect.ClearLine))
  }

  // ---- needs ------------------------------------------------------------------------------------------------------

  @Test fun aNeedsGetsTheCardOnceAndReportsTheBudget() {
    val p = feed(0, task("n", "needs"))
    assertEquals(Presentation.Needs("n", "ask-n"), p)
    assertTrue(effects.any { it is Effect.PostNeeds && it.task.id == "n" })
    assertTrue(effects.contains(Effect.ExpandCard))
    assertTrue(effects.contains(Effect.ReportShown("n", "needs")))
    feed(1, task("n", "needs"))
    assertFalse("the same card is not posted or charged again", effects.any { it is Effect.PostNeeds || it is Effect.ReportShown })
  }

  @Test fun pressingAButtonAnswersThroughTheBrokerAndTheCardGoes() {
    feed(0, task("n", "needs"))
    assertEquals(Presentation.Idle, step(NotchEvent.Action("o0"), context(1)))
    assertTrue(effects.contains(Effect.Answer("n", "ask-n", "o0")))
    assertTrue(effects.contains(Effect.CancelIsland("n")))
    // The task still asks (the broker has not published the answer yet): nothing is drawn for it meanwhile.
    assertEquals(Presentation.Idle, feed(2, task("n", "needs")))
    assertFalse(effects.any { it is Effect.PostNeeds })
    // The broker published it: the task runs again, and the answered ask is forgotten.
    feed(3, task("n", "running", startedAt = WALL))
    assertTrue(state.answered.isEmpty())
  }

  @Test fun oneCardAtATimeAndTheSecondNeedsWaitsAsASolidLine() {
    feed(0, task("a", "needs"))
    assertEquals(Presentation.Needs("a", "ask-a"), feed(1, task("a", "needs"), task("b", "needs")))
    assertEquals(listOf("b"), state.queue)
    // a is answered and leaves needs: b gets the card.
    step(NotchEvent.Action("o0"), context(2))
    assertEquals(Presentation.Needs("b", "ask-b"), feed(3, task("a", "running", startedAt = WALL), task("b", "needs")))
  }

  @Test fun theBudgetHoldsANeedsBackAsTheSolidLine() {
    assertEquals(Presentation.Line(null, true), feed(0, task("n", "needs"), hourUsed = 2))
    assertTrue(effects.contains(Effect.ReportShown("n", "silenced")))
    assertFalse(effects.any { it is Effect.PostNeeds })
  }

  @Test fun aLockedOrBusyScreenHoldsTheCardUntilItIsFree() {
    // Locked: held back as the solid line (no window is drawn on a locked screen; the notification carries it).
    assertEquals(Presentation.Line(null, true), feed(0, task("n", "needs"), locked = true))
    assertTrue(effects.none { it is Effect.PostNeeds })
    assertEquals(Presentation.Needs("n", "ask-n"), feed(1, task("n", "needs")))
    state = NotchState()
    assertEquals(Presentation.Line(null, true), step(NotchEvent.Feed(snapshot(2, task("m", "needs"))), context(2, userBusy = true)))
    assertEquals(Presentation.Line(null, true), step(NotchEvent.Context, context(3, otherCardOpen = true)))
    assertEquals(Presentation.Needs("m", "ask-m"), step(NotchEvent.Context, context(4)))
  }

  @Test fun enteringTheChatOrTheTaskMovingOnTakesTheCardAway() {
    feed(0, task("n", "needs"))
    assertEquals(Presentation.Idle, step(NotchEvent.Context, context(1, visible = setOf("th-n"))))
    assertTrue(effects.contains(Effect.CancelIsland("n")))
    state = NotchState()
    feed(2, task("m", "needs"))
    assertEquals(Presentation.Line(null, false), feed(3, task("m", "running", tracked = true)))
    assertTrue(effects.contains(Effect.CancelIsland("m")))
  }

  @Test fun aClosedCardStaysClosed() {
    feed(0, task("n", "needs"))
    step(NotchEvent.CardClosed, context(1))
    assertEquals(Presentation.Line(null, true), feed(2, task("n", "needs")))
    assertFalse(effects.any { it is Effect.PostNeeds })
    // A new ask of the same task is a new card.
    assertEquals(Presentation.Needs("n", "ask-2"), feed(3, task("n", "needs", needs = needsOf("ask-2"))))
  }

  // ---- 2.7.2 results ----------------------------------------------------------------------------------------------

  @Test fun aResultLightsTheLineForTenSecondsWithACapsuleAndNeverOpensByItself() {
    feed(0, task("d", "running", startedAt = WALL - 30_000))
    val lit = feed(100, task("d", "done", result = "a long enough reply that is not short at all"))
    assertEquals(Presentation.Lit("d", 10_100, 100), lit)
    assertTrue(effects.any { it is Effect.PostLitCapsule && it.task.id == "d" })
    assertTrue(effects.contains(Effect.FlashGreen))
    assertEquals(FlashColor.Green, state.flash?.color)
    assertTrue(effects.contains(Effect.Schedule(1_100)))
    assertTrue(step(NotchEvent.Tick, context(10_099)) is Presentation.Lit)
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(10_100)))
    assertTrue(effects.contains(Effect.CancelIsland("d")))
    assertTrue(effects.contains(Effect.ClearLine))
    // Each task lights once.
    feed(10_200, task("d", "done", result = "a long enough reply that is not short at all"))
    assertEquals(Presentation.Idle, state.presentation)
    assertTrue(effects.none { it is Effect.PostLitCapsule })
  }

  @Test fun tappingTheCapsuleOpensTheReplyCard() {
    feed(0, task("d", "done", result = "a reply that is long enough to stay a lit line"))
    assertEquals(Presentation.Card("d"), step(NotchEvent.TapCapsule, context(2_000)))
    assertFalse("the card is the capsule's own activity", effects.contains(Effect.CancelIsland("d")))
    assertEquals(Presentation.Card("d"), step(NotchEvent.Tick, context(20_000)))
    assertEquals(Presentation.Idle, step(NotchEvent.CardClosed, context(21_000)))
    assertTrue(effects.contains(Effect.CancelIsland("d")))
  }

  @Test fun aResultOnADarkOrLockedScreenLightsAfterTheNextUnlock() {
    feed(0, task("d", "running"))
    assertEquals(Presentation.Idle, feed(10, task("d", "done", result = "a reply long enough to be lit"), locked = true))
    assertTrue(effects.none { it is Effect.PostLitCapsule })
    // 20 minutes later the user unlocks: it lights then, for the full 10 s.
    val unlocked = step(NotchEvent.Context, context(1_200_000, wall = WALL + 1_200_000))
    assertEquals(Presentation.Lit("d", 1_210_000, 1_200_000), unlocked)
  }

  @Test fun aDeferredResultOlderThanTheDeferLimitNeverLights() {
    feed(0, task("d", "running"))
    feed(10, task("d", "done", result = "a reply long enough to be lit"), locked = true)
    assertEquals(Presentation.Idle, step(NotchEvent.Context, context(3_700_000, wall = WALL + 3_700_000)))
    assertTrue(effects.none { it is Effect.PostLitCapsule })
  }

  @Test fun newerResultsMoveTheLitLineButAtMostThirtySecondsFromFirstLight() {
    val long = "a reply that is long enough to stay lit"
    val a = task("a", "done", result = long)
    feed(0, a)
    val b = task("b", "done", updatedAt = WALL + 8_000, result = long)
    assertEquals(Presentation.Lit("b", 18_000, 0), feed(8_000, a, b))
    assertTrue(effects.contains(Effect.CancelIsland("a")))
    val c = task("c", "done", updatedAt = WALL + 16_000, result = long)
    assertEquals(Presentation.Lit("c", 26_000, 0), feed(16_000, a, b, c))
    // A fourth while still lit: now + 10 s would pass first light + 30 s, so the cap decides.
    assertEquals(Presentation.Lit("d", 30_000, 0), feed(24_000, a, b, c, task("d", "done", updatedAt = WALL + 24_000, result = long)))
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(30_000)))
    // Once out, the next result lights afresh.
    assertEquals(Presentation.Lit("e", 41_000, 31_000), feed(31_000, task("e", "done", updatedAt = WALL + 31_000, result = long)))
  }

  @Test fun inTheChatNothingLights() {
    feed(0, task("d", "running"))
    assertEquals(Presentation.Idle, feed(1, task("d", "done", result = "a reply long enough to be lit"), visible = setOf("th-d")))
    // Leaving the chat afterwards does not light it either: it was seen.
    assertEquals(Presentation.Idle, step(NotchEvent.Context, context(2)))
  }

  @Test fun aResultFromBeforeThisProcessThatWasNeverSeenRunningIsNotNews() {
    assertEquals(Presentation.Idle, step(NotchEvent.Feed(snapshot(1, task("old", "done", updatedAt = WALL - 120_000, result = "long enough reply text"))),
      context(0, startWall = WALL - 60_000)))
    state = NotchState()
    feed(0, task("x", "running"))
    assertTrue(step(NotchEvent.Feed(snapshot(2, task("x", "done", updatedAt = WALL - 120_000, result = "long enough reply text"))),
      context(1, startWall = WALL - 60_000)) is Presentation.Lit)
  }

  @Test fun aShortAnswerToAnActionIsAHint() {
    feed(0, task("d", "running", ack = true))
    val hint = feed(1, task("d", "done", result = "已存好", ack = true))
    assertEquals(Presentation.Hint("已存好", false, 1_801), hint)
    assertTrue(effects.contains(Effect.ShowHint("已存好", false, 1_800)))
    assertTrue("a user-caused hint is not charged", effects.none { it is Effect.ReportShown })
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(1_801)))
  }

  @Test fun failures() {
    // In a chat (its thread exists, the user is elsewhere): flash red, then lit like a result.
    feed(0, task("f", "running"))
    assertEquals("f", (feed(1, task("f", "failed", result = "Background execution failed.")) as Presentation.Lit).taskId)
    assertEquals(FlashColor.Red, state.flash?.color)
    // Outside any chat, with budget: one plain line, charged.
    state = NotchState()
    feed(0, task("g", "running", threadId = null))
    assertEquals(Presentation.Hint("Mac offline", true, 1_801), feed(1, task("g", "failed", threadId = null, result = "Mac offline")))
    assertTrue(effects.contains(Effect.ReportShown("g", "hint")))
    // Outside any chat, no budget left: only the red flash.
    state = NotchState()
    feed(0, task("h", "running", threadId = null))
    assertEquals(Presentation.Idle, feed(1, task("h", "failed", threadId = null, result = "x"), hourUsed = 2))
    assertTrue(effects.contains(Effect.FlashRed))
    assertTrue("the flash keeps the line window", FusionNotchReducer.drawsLine(state, 2))
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(1_001)))
    assertTrue(effects.contains(Effect.ClearLine))
  }

  @Test fun stoppedTasksNeverShow() {
    feed(0, task("s", "running"))
    assertEquals(Presentation.Idle, feed(1, task("s", "stopped")))
    assertTrue(effects.none { it is Effect.FlashRed || it is Effect.PostLitCapsule })
  }

  // ---- hints from other parts -------------------------------------------------------------------------------------

  @Test fun hintRequestsLastTheirTimeAreCutAndNeverCoverACard() {
    assertEquals(Presentation.Hint("已插入 · 检查后再发送", false, 1_800), step(NotchEvent.HintRequest("已插入 · 检查后再发送", false, false), context(0)))
    assertEquals(Presentation.Hint("需要权限", true, 6_000), step(NotchEvent.HintRequest("需要权限", true, true), context(0)))
    val long = step(NotchEvent.HintRequest("一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十", false, false), context(0)) as Presentation.Hint
    assertEquals(24, long.text.codePointCount(0, long.text.length))
    assertTrue("a cut text says so", long.text.endsWith("…"))
    state = NotchState()
    feed(0, task("n", "needs"))
    assertEquals(Presentation.Needs("n", "ask-n"), step(NotchEvent.HintRequest("x", false, false), context(1)))
  }

  // ---- covered lit lines come back (Fable M8) ---------------------------------------------------------------------

  private val longReply = "a reply that is long enough to stay a lit line"

  @Test fun aHintOverALitLineGivesItBackForTheRestOfItsTimeWithoutAFlash() {
    feed(0, task("d", "done", result = longReply))
    assertEquals(Presentation.Lit("d", 10_000, 0), state.presentation)
    val hint = step(NotchEvent.HintRequest("已收藏", false, false), context(3_000)) as Presentation.Hint
    assertEquals(Presentation.Lit("d", 10_000, 0), hint.resume)
    assertFalse("the capsule stays under the hint", effects.contains(Effect.CancelIsland("d")))
    assertEquals(Presentation.Lit("d", 10_000, 0), step(NotchEvent.Tick, context(4_800)))
    assertTrue(effects.contains(Effect.DrawLine))
    assertTrue("no second flash, no second light", effects.none { it == Effect.FlashGreen || it is Effect.PostLitCapsule })
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(10_000)))
    assertTrue(effects.contains(Effect.CancelIsland("d")))
  }

  @Test fun aHintThatOutlastsTheLitLineLetsItGo() {
    feed(0, task("d", "done", result = longReply))
    step(NotchEvent.HintRequest("需要权限", true, true), context(8_000)) // 6 s permission hint, past the 10 s
    assertTrue(step(NotchEvent.Tick, context(10_000)) is Presentation.Hint)
    assertTrue("its capsule goes at its own deadline", effects.contains(Effect.CancelIsland("d")))
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(14_000)))
  }

  @Test fun tappingTheCapsuleUnderAHintOpensTheCard() {
    feed(0, task("d", "done", result = longReply))
    step(NotchEvent.HintRequest("已收藏", false, false), context(1_000))
    assertEquals(Presentation.Card("d"), step(NotchEvent.TapCapsule, context(1_500)))
  }

  @Test fun aNeedsCardOverALitLineGivesItBackAfterwardsIfInTime() {
    feed(0, task("d", "done", result = longReply))
    val needs = feed(2_000, task("d", "done", result = longReply), task("n", "needs")) as Presentation.Needs
    assertEquals(Presentation.Lit("d", 10_000, 0), needs.resume)
    assertTrue(effects.contains(Effect.CancelIsland("d")))
    assertEquals(Presentation.Lit("d", 10_000, 0), step(NotchEvent.Action("o0"), context(4_000)))
    assertTrue("the capsule is posted again, marked resumed", effects.any { it is Effect.PostLitCapsule && it.task.id == "d" && it.resumed })
    assertTrue(effects.none { it == Effect.FlashGreen })
    assertTrue(effects.contains(Effect.DrawLine))
    // Too late: the card stayed past the lit line's deadline.
    state = NotchState()
    feed(0, task("d", "done", result = longReply))
    feed(2_000, task("d", "done", result = longReply), task("n", "needs"))
    // The closed card's ask stays as the solid line; the lit line does not come back.
    assertEquals(Presentation.Line(null, true), step(NotchEvent.CardClosed, context(12_000)))
    assertTrue(effects.none { it is Effect.PostLitCapsule })
  }

  @Test fun progressNeverDrawsPastTheTrack() {
    assertEquals(Presentation.Line(1f, false), feed(0, task("a", "running", tracked = true, progress = 7 to 4)))
  }

  @Test fun aCutTextEndsInAnEllipsis() {
    assertEquals("Background execution fa…", FusionNotchReducer.cut("Background execution failed. Try again.", 24))
    assertEquals("短句", FusionNotchReducer.cut("  短句 ", 24))
    assertEquals("一二三…", FusionNotchReducer.cut("一二三四五", 4))
    val emoji = FusionNotchReducer.cut("😀".repeat(30), 24)
    assertEquals(24, emoji.codePointCount(0, emoji.length))
    // The failure hint outside a chat (Fable M6).
    feed(0, task("g", "running", threadId = null))
    val hint = feed(1, task("g", "failed", threadId = null, result = "Background execution failed. Try again.")) as Presentation.Hint
    assertEquals("Background execution fa…", hint.text)
  }

  // ---- circuit breaker and reveal ---------------------------------------------------------------------------------

  @Test fun anAllNoneTableTakesBackALitLineAndAnOpenCardAtOnce() {
    val none: (Map<String, Any>) -> String = { "none" }
    feed(0, task("d", "done", result = longReply))
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(1_500), none))
    assertTrue(effects.contains(Effect.CancelIsland("d")))
    assertTrue(effects.contains(Effect.ClearLine))
    state = NotchState()
    feed(0, task("n", "needs"))
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(1), none))
    assertTrue(effects.contains(Effect.CancelIsland("n")))
    // needsQuiet (budget, a busy screen) never takes back a card already open.
    state = NotchState()
    feed(0, task("n", "needs"))
    assertEquals(Presentation.Needs("n", "ask-n"), step(NotchEvent.Tick, context(1)) { if (it["kind"] == "needs") "needsQuiet" else "none" })
  }

  @Test fun anAllNoneTableTurnsTheNotchOff() {
    val none: (Map<String, Any>) -> String = { "none" }
    feed(0, task("a", "running"))
    assertEquals(Presentation.Line(null, false), state.presentation)
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(1), none))
    assertTrue(effects.contains(Effect.ClearLine))
    assertEquals(Presentation.Idle, step(NotchEvent.Feed(snapshot(5, task("n", "needs"), task("d", "done", result = "long reply text here"))), context(5), none))
    assertTrue(effects.none { it is Effect.PostNeeds || it is Effect.PostLitCapsule })
  }

  @Test fun revealKeepsQuestionsAndQuietsResultsUnlessTheTableIsOff() {
    assertEquals(FusionSeams.Reveal.Card, NotchPart.reveal(needsUser = true, failed = false, admit))
    assertEquals(FusionSeams.Reveal.Quiet, NotchPart.reveal(needsUser = false, failed = false, admit))
    assertEquals(FusionSeams.Reveal.Quiet, NotchPart.reveal(needsUser = false, failed = true, admit))
    assertEquals(FusionSeams.Reveal.Card, NotchPart.reveal(needsUser = false, failed = false) { "none" })
    assertEquals(FusionSeams.Reveal.Card, NotchPart.reveal(needsUser = false, failed = false) { throw IllegalStateException("broken table") })
  }

  // ---- restart ------------------------------------------------------------------------------------------------------

  @Test fun aRestartKeepsTheLitDeadlineAndNeverRelights() {
    feed(0, task("d", "running"))
    feed(1_000, task("d", "done", result = "a reply long enough to be lit"))
    val cell = NotchMemory.toCell(state, 4_000, WALL + 4_000)
    assertEquals("lit", cell["presentation"])
    assertEquals(WALL + 11_000, cell["until"])
    assertEquals(WALL + 1_000, cell["firstLit"])
    // A new process: its elapsed clock is unrelated (here 50 000), the wall clock went on 2 s.
    state = NotchMemory.restore(cell, 50_000, WALL + 6_000)
    assertEquals(Presentation.Lit("d", 55_000, 45_000), state.presentation)
    step(NotchEvent.Feed(snapshot(9, task("d", "done", result = "a reply long enough to be lit"))), context(50_001, wall = WALL + 6_001, startWall = WALL + 6_000))
    assertTrue("restored, not lit again", effects.none { it is Effect.PostLitCapsule })
    assertEquals(Presentation.Idle, step(NotchEvent.Tick, context(55_000, wall = WALL + 11_000)))
    // Past its deadline while Home was dead: it starts idle and the task stays lit-once.
    val late = NotchMemory.restore(cell, 0, WALL + 20_000)
    assertEquals(Presentation.Idle, late.presentation)
    assertEquals(listOf("d"), late.litOnce)
  }

  // ---- invariants under random events -------------------------------------------------------------------------------

  @Test fun fourInvariantsHoldOverOneHundredThousandRandomEvents() {
    val random = Random(20261210)
    val ids = listOf("a", "b", "c", "d", "e")
    var elapsed = 0L
    var seq = 0L
    var s = NotchState()
    val lights = HashMap<String, Int>()
    val states = listOf("running", "needs", "done", "failed", "stopped")
    var current = mutableMapOf<String, JSONObject>()
    repeat(100_000) { n ->
      elapsed += random.nextLong(0, 3_000)
      val ctx = context(elapsed, wall = WALL + elapsed, visible = if (random.nextInt(12) == 0) setOf("th-" + ids.random(random)) else emptySet(),
        locked = random.nextInt(15) == 0, otherCardOpen = random.nextInt(20) == 0, userBusy = random.nextInt(25) == 0, startWall = WALL - 1)
      val event: NotchEvent = when (random.nextInt(9)) {
        0, 1, 2 -> {
          val id = ids.random(random)
          if (random.nextInt(6) == 0) current.remove(id)
          else current[id] = task(id, states.random(random), startedAt = WALL + elapsed - random.nextLong(0, 40_000), updatedAt = WALL + elapsed,
            needs = needsOf("ask-$id-${random.nextInt(3)}"), result = if (random.nextBoolean()) "ok" else "a reply long enough to be lit",
            ack = random.nextInt(4) == 0, tracked = random.nextInt(4) == 0, hidden = random.nextInt(20) == 0, threadId = if (random.nextInt(5) == 0) null else "th-$id")
          NotchEvent.Feed(snapshot(++seq, *current.values.toTypedArray(), hourUsed = random.nextInt(3)))
        }
        3 -> NotchEvent.Tick
        4 -> NotchEvent.Context
        5 -> NotchEvent.TapCapsule
        6 -> NotchEvent.Action("o" + random.nextInt(2))
        7 -> if (random.nextBoolean()) NotchEvent.CardClosed else NotchEvent.Dismissed
        else -> NotchEvent.HintRequest("hint $n", random.nextBoolean(), random.nextInt(5) == 0)
      }
      val before = s.presentation
      val (next, out) = FusionNotchReducer.reduce(s, event, ctx, admit, params)
      val p = next.presentation
      // R3: a reply card only ever follows a tap on that task's lit capsule.
      if (p is Presentation.Card && before != p) {
        assertEquals("card without a tap at event $n", NotchEvent.TapCapsule, event)
        // The capsule is that of a lit line, shown or kept under a hint.
        val litBefore = before as? Presentation.Lit ?: (before as Presentation.Hint).resume
        assertEquals(p.taskId, litBefore!!.taskId)
      }
      // R3: a needs card is only for a task that asks now.
      if (p is Presentation.Needs) {
        val asked = next.snapshot.tasks.orEmpty().firstOrNull { it.id == p.taskId }
        assertEquals("needs card for a task that does not ask, event $n", FusionSnapshot.State.Needs, asked?.state)
      }
      // Each task lights at most once.
      out.filterIsInstance<Effect.PostLitCapsule>().filter { !it.resumed }.forEach { lights.merge(it.task.id, 1, Int::plus) }
      // A lit line back from under a card or a hint never flashes again.
      if (out.any { it is Effect.PostLitCapsule && it.resumed }) assertTrue(out.none { it == Effect.FlashGreen || it == Effect.FlashRed })
      // A lit line never lasts longer than litMaxMs from its first light.
      if (p is Presentation.Lit) assertTrue("lit beyond litMaxMs at event $n", p.untilElapsed - p.firstLitElapsed <= params.litMaxMs)
      // R4 holds by construction (one presentation); the island never carries two of ours either.
      assertTrue(out.filterIsInstance<Effect.PostNeeds>().size + out.filterIsInstance<Effect.PostLitCapsule>().size <= 1)
      s = next
    }
    assertTrue("no task lit twice: $lights", lights.values.all { it == 1 })
    assertTrue("the run exercised lit lines", lights.isNotEmpty())
  }
}
