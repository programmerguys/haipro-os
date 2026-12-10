// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import org.agentos.agent.home.assistant.AssistantState
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.assistant.IslandMode

/**
 * Where an in-place answer lands (Fusion contract §3.3 "答案怎么落", "后台去做"), as a pure function of the assistant's
 * state over time. No Android; every time is passed in.
 *
 * - **A plain question** (typed or spoken in the bar) answers on the island card, as today. Nothing here changes it.
 * - **A card action** (the user tapped one of the reply's own follow-ups, `reply_N`): that turn is *acknowledged*
 *   ([Ack], window [Params.ackWindowMs] for its turn to start). The card collapses to the camera pill at once
 *   ([Effect.Collapse]); when that turn ends with a reply of at most [Params.hintMaxChars] characters it becomes one
 *   notch line ([Effect.Hint], cause `UserActionResult`); a longer reply stays behind the pill, one tap away. Only
 *   with the notch installed (FM-1): without it a hint is a no-op, so the card is left exactly as today and the
 *   answer is never hidden.
 * - **"Do it in the background"** is offered ([Effect.Offer]) once a turn the card shows has run
 *   [Params.backgroundAfterMs]; taking it collapses the card and marks the task tracked (FM-1's line follows).
 *   [Effect.Withdraw] when the turn is no longer running.
 *
 * A second card action before the first's turn started replaces it: the newest tap owns the next turn.
 */
class AnswerRule(private val params: Params) {
  data class Params(val ackWindowMs: Long, val hintMaxChars: Int, val backgroundAfterMs: Long = BACKGROUND_AFTER_MS)

  data class Ack(val threadId: String, val text: String, val at: Long, val turnBefore: String?, val turnId: String? = null)

  data class Offer(val threadId: String, val turnId: String, val taskId: String?)

  data class State(
    val ack: Ack? = null,
    val runningTurn: String? = null,
    val runningSince: Long = 0,
    val offer: Offer? = null,
    /** The last hint shown (for `fusion/state`). */
    val lastHint: String? = null,
    /** The turn whose offer was taken: never offered again. */
    val takenTurn: String? = null,
  )

  sealed interface Effect {
    data object Collapse : Effect
    data class Hint(val text: String) : Effect
    data class Offer(val offer: AnswerRule.Offer) : Effect
    data object Withdraw : Effect
  }

  /** Written on the main thread only; read from the Agent port's binder thread. */
  @Volatile var state = State()
    private set

  /** One state change of the assistant ([previous] → [next]) at [now] (elapsed ms). */
  fun on(previous: AssistantState, next: AssistantState, now: Long, notchInstalled: Boolean): List<Effect> {
    val effects = ArrayList<Effect>()
    var s = state
    // 1. A card action: the new pending text is one of the previous reply's own suggestions, sent with no bar open.
    val pending = next.pending
    if (pending != null && pending != previous.pending && next.entry == EntryMode.None && next.threadId != null &&
      previous.turn?.suggestions?.any { it.reply == pending } == true) {
      s = s.copy(ack = Ack(next.threadId, pending, now, previous.turn.turnId))
      if (notchInstalled) effects += Effect.Collapse
    }
    // 2. Bind the acknowledged tap to the first new turn of its conversation.
    val ack = s.ack
    val turn = next.turn
    if (ack != null && ack.turnId == null) {
      s = when {
        next.threadId != ack.threadId -> s.copy(ack = null)
        turn != null && turn.turnId != ack.turnBefore -> s.copy(ack = ack.copy(turnId = turn.turnId))
        now - ack.at > params.ackWindowMs -> s.copy(ack = null)
        else -> s
      }
    }
    // 3. The acknowledged turn ended: a short reply is a hint; anything else stays behind the pill.
    val bound = s.ack
    if (bound?.turnId != null && turn != null && turn.turnId == bound.turnId && !turn.active && !next.needsUser) {
      val reply = turn.reply ?: turn.headline
      if (!turn.failed && next.error == null && reply != null && notchInstalled && short(reply)) {
        effects += Effect.Hint(reply.trim())
        s = s.copy(lastHint = reply.trim())
      }
      s = s.copy(ack = null)
    } else if (bound?.turnId != null && (next.threadId != bound.threadId || (turn != null && turn.turnId != bound.turnId))) {
      s = s.copy(ack = null) // replaced by another turn or conversation
    }
    // 4. "Do it in the background": a turn on the card running for a while.
    val running = turn != null && turn.active && next.working && next.entry == EntryMode.None &&
      next.island in CARD && next.threadId != null
    if (running) {
      if (s.runningTurn != turn!!.turnId) s = s.copy(runningTurn = turn.turnId, runningSince = now)
      if (s.offer == null && turn.turnId != s.takenTurn && now - s.runningSince >= params.backgroundAfterMs) {
        val offer = Offer(next.threadId!!, turn.turnId, next.taskId)
        s = s.copy(offer = offer)
        effects += Effect.Offer(offer)
      }
    } else {
      if (s.offer != null) effects += Effect.Withdraw
      s = s.copy(runningTurn = null, offer = null)
    }
    state = s
    return effects
  }

  /** Time passing with no state change (the offer's 8 s, the ack window). */
  fun tick(current: AssistantState, now: Long, notchInstalled: Boolean): List<Effect> = on(current, current, now, notchInstalled)

  /** The offer was taken: it is not offered again for that turn. Returns the offer, or null when none was open. */
  fun take(): Offer? {
    val offer = state.offer ?: return null
    state = state.copy(offer = null, takenTurn = offer.turnId)
    return offer
  }

  fun short(text: String): Boolean {
    val t = text.trim()
    return t.isNotEmpty() && t.codePointCount(0, t.length) <= params.hintMaxChars && '\n' !in t
  }

  companion object {
    /** The card offers "do it in the background" after the turn has run this long (contract §3.3). */
    const val BACKGROUND_AFTER_MS = 8_000L
    private val CARD = setOf(IslandMode.Expanded, IslandMode.Full)
  }
}
