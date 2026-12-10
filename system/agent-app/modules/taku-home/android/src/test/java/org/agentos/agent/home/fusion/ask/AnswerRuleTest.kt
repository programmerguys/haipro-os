// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import org.agentos.agent.home.assistant.AssistantState
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.assistant.IslandMode
import org.agentos.agent.home.assistant.Suggestion
import org.agentos.agent.home.assistant.TurnView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-2: where an answer lands, "do it in the background" (contract §3.3). */
class AnswerRuleTest {
  private val params = AnswerRule.Params(ackWindowMs = 15_000, hintMaxChars = 24)
  private val suggestions = listOf(Suggestion("reply_1", "加到日历", "把它加到日历"), Suggestion("reply_2", "发给 Maya", "发给 Maya"))

  private fun turn(id: String, active: Boolean, reply: String? = null, failed: Boolean = false, sugg: List<Suggestion> = emptyList()) =
    TurnView(id, "q", active, failed, reply, reply, emptyList(), sugg)

  /** The card shows turn t1's answer with two follow-ups. */
  private val answered = AssistantState(threadId = "th", island = IslandMode.Expanded, turn = turn("t1", false, "周六 19:30，望京店", sugg = suggestions))
  /** The user tapped follow-up 1: its text is pending, no bar is open. */
  private val tapped = answered.copy(pending = "把它加到日历", sending = true)
  private val working = tapped.copy(pending = null, sending = false, turn = turn("t2", true), task = "running")

  @Test fun aCardActionCollapsesAndAShortReplyBecomesAHint() {
    val rule = AnswerRule(params)
    assertEquals(listOf(AnswerRule.Effect.Collapse), rule.on(answered, tapped, 0, notchInstalled = true))
    assertTrue(rule.on(tapped, working, 500, true).isEmpty())
    assertEquals("t2", rule.state.ack?.turnId)
    val done = working.copy(turn = turn("t2", false, "已加到日历 · 周六 19:30"), task = "completed", island = IslandMode.Collapsed)
    assertEquals(listOf(AnswerRule.Effect.Hint("已加到日历 · 周六 19:30")), rule.on(working, done, 4_000, true))
    assertNull(rule.state.ack)
  }

  @Test fun aLongReplyStaysBehindThePill() {
    val rule = AnswerRule(params)
    rule.on(answered, tapped, 0, true)
    rule.on(tapped, working, 500, true)
    val long = "已经加到日历：周六 19:30 望京店，提前一小时提醒你，并且把地址发到了群里。"
    val done = working.copy(turn = turn("t2", false, long), task = "completed")
    assertTrue(rule.on(working, done, 4_000, true).isEmpty())
    assertNull(rule.state.ack)
  }

  @Test fun withoutTheNotchTheCardIsLeftAsToday() {
    val rule = AnswerRule(params)
    assertTrue("no collapse: a hint would be a no-op and the answer would be hidden", rule.on(answered, tapped, 0, false).isEmpty())
    rule.on(tapped, working, 500, false)
    val done = working.copy(turn = turn("t2", false, "好了"), task = "completed")
    assertTrue(rule.on(working, done, 4_000, false).isEmpty())
  }

  @Test fun aFailedTurnIsNoHint() {
    val rule = AnswerRule(params)
    rule.on(answered, tapped, 0, true)
    rule.on(tapped, working, 500, true)
    val failed = working.copy(turn = turn("t2", false, "x", failed = true), task = "failed")
    assertTrue(rule.on(working, failed, 4_000, true).isEmpty())
    assertNull(rule.state.ack)
  }

  @Test fun typedTextIsNotACardAction() {
    val rule = AnswerRule(params)
    val typed = answered.copy(entry = EntryMode.Text, pending = "把它加到日历", sending = true)
    assertTrue("same words typed in the bar are a plain question", rule.on(answered, typed, 0, true).isEmpty())
    assertNull(rule.state.ack)
    val other = answered.copy(pending = "别的问题", sending = true)
    assertTrue(rule.on(answered, other, 0, true).isEmpty())
  }

  @Test fun anAckWhoseTurnNeverStartsExpires() {
    val rule = AnswerRule(params)
    rule.on(answered, tapped, 0, true)
    rule.on(tapped, tapped, 14_000, true)
    assertTrue(rule.state.ack != null)
    rule.tick(tapped, 15_001, true)
    assertNull(rule.state.ack)
  }

  @Test fun theNewestTapOwnsTheNextTurn() {
    val rule = AnswerRule(params)
    rule.on(answered, tapped, 0, true)
    val second = tapped.copy(pending = "发给 Maya")
    rule.on(tapped, second, 200, true)
    assertEquals("发给 Maya", rule.state.ack?.text)
    rule.on(second, working, 600, true)
    assertEquals("t2", rule.state.ack?.turnId)
  }

  @Test fun anotherTurnOrConversationDropsTheAck() {
    val rule = AnswerRule(params)
    rule.on(answered, tapped, 0, true)
    rule.on(tapped, working, 500, true)
    val elsewhere = working.copy(threadId = "other", turn = turn("x1", true))
    rule.on(working, elsewhere, 900, true)
    assertNull(rule.state.ack)
  }

  @Test fun backgroundIsOfferedAfterEightSecondsAndOnlyOnce() {
    val rule = AnswerRule(params)
    val running = AssistantState(threadId = "th", taskId = "task-9", island = IslandMode.Expanded, turn = turn("t5", true), task = "running")
    val idle = AssistantState(threadId = "th", island = IslandMode.Expanded)
    assertTrue(rule.on(idle, running, 0, true).isEmpty())
    assertTrue(rule.tick(running, 7_999, true).isEmpty())
    assertEquals(listOf(AnswerRule.Effect.Offer(AnswerRule.Offer("th", "t5", "task-9"))), rule.tick(running, 8_000, true))
    assertTrue("offered once", rule.tick(running, 9_000, true).isEmpty())
    assertEquals(AnswerRule.Offer("th", "t5", "task-9"), rule.take())
    assertNull("nothing left to take", rule.take())
    val collapsed = running.copy(island = IslandMode.Collapsed)
    assertTrue(rule.on(running, collapsed, 9_100, true).isEmpty())
    assertTrue("re-expanded: a taken turn is never offered again", rule.tick(running, 30_000, true).isEmpty())
  }

  @Test fun theOfferIsWithdrawnWhenTheTurnEnds() {
    val rule = AnswerRule(params)
    val running = AssistantState(threadId = "th", island = IslandMode.Expanded, turn = turn("t5", true), task = "running")
    rule.on(running, running, 0, true)
    rule.tick(running, 8_000, true)
    val done = running.copy(turn = turn("t5", false, "好"), task = "completed")
    assertEquals(listOf(AnswerRule.Effect.Withdraw), rule.on(running, done, 9_000, true))
    assertNull(rule.state.offer)
  }

  @Test fun theBarOpenIsNoOffer() {
    val rule = AnswerRule(params)
    val inBar = AssistantState(entry = EntryMode.Text, threadId = "th", island = IslandMode.Expanded, turn = turn("t5", true), task = "running")
    rule.on(inBar, inBar, 0, true)
    assertTrue(rule.tick(inBar, 20_000, true).isEmpty())
  }

  @Test fun shortMeansAtMostTheLimitOnOneLine() {
    val rule = AnswerRule(params)
    assertTrue(rule.short("一二三四五六七八九十一二三四五六七八九十一二三四"))
    assertTrue(!rule.short("一二三四五六七八九十一二三四五六七八九十一二三四五"))
    assertTrue(!rule.short("两行\n内容"))
    assertTrue(!rule.short("   "))
    assertTrue("emoji count as one character each", rule.short("😀".repeat(24)))
  }
}
