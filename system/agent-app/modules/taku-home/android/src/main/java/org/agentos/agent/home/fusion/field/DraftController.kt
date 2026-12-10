// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import org.json.JSONArray
import org.json.JSONObject

/**
 * The draft card's state machine (contract §2.7.3), as a pure function so every rule runs on the JVM
 * (`DraftControllerTest`). Inputs are the feed's `field` section (the broker's drafts, the front app), the user's taps
 * and the clock; outputs are what the card shows and the effects the runtime performs ([Effect]).
 *
 * - A draft pops only as the answer to the user's own invocation (`UserActionResult`): within [POP_WINDOW_MS] of it,
 *   while the target app is in front, and when the probe did not find the target gone. Otherwise it parks (the -1
 *   page lists it for 10 minutes) and nothing appears.
 * - Insert is the whole confirmation: one tap, no second dialog. The card shows 「正在写入」 until the broker
 *   reports `inserted` (the card leaves, the notch says 「已插入 · 检查后再发送」) or `failed` (the reason stays on
 *   the card, the button becomes 重试).
 * - It leaves by itself when the target app leaves the front or after [Params.idleDismissMs] without a touch; a
 *   48 dp swipe down dismisses it. Every dismissal parks the draft (never deletes it).
 * - While the card is up it follows the keyboard: a change in the keyboard's height ([Event.Ime]) asks for a fresh
 *   probe ([Effect.Reanchor]); the new anchor arrives with the feed and the window moves.
 * - Nothing here can send: the only write effect is [Effect.Insert], and only a tap on the card produces it
 *   ([AGENT_ACTIONS] has no insert).
 */
object DraftController {
  const val POP_WINDOW_MS = 5 * 60_000L
  /** How long a fresh draft waits for its probe (where the field and the keyboard are) before using the fallback spot. */
  const val ANCHOR_WAIT_MS = 1_500L
  /** The insert helper's own deadline is 12 s; past this the card stops waiting and says so. */
  const val INSERT_WAIT_MS = 14_000L
  /** An invocation in the same app re-shows a parked draft this long after it. */
  const val ARM_WINDOW_MS = 5 * 60_000L

  /**
   * What `fusion/act {part: "field"}` may press for an Agent. Never insert: the user's tap on 「插入」 is the only
   * write (b3 「不点不写」, deviation 2); an Agent asking for it gets [INSERT_USER_ONLY].
   */
  val AGENT_ACTIONS: Map<String, Event> get() = mapOf("rewrite" to Event.TapRewrite, "dismiss" to Event.Swipe)
  const val INSERT_USER_ONLY = "FIELD_INSERT_USER_ONLY"

  /** The event an Agent's `fusion/act` action maps to; `insert` and anything unknown are refused. */
  fun agentEvent(action: String): Event = AGENT_ACTIONS[action] ?: throw org.agentos.agent.home.assistant.AssistantException(
    if (action == "insert") "PERMISSION_DENIED" else "INVALID_ARGUMENT",
    if (action == "insert") "$INSERT_USER_ONLY: only the user's tap on the card inserts" else "action must be rewrite or dismiss",
  )

  data class Anchor(val fieldTop: Int, val imeTop: Int, val screenHeight: Int, val error: String?, val at: Long)

  data class Draft(
    val id: String,
    val conversationId: String,
    val state: String,
    val text: String,
    val app: String,
    val pkg: String,
    val error: String?,
    val copied: Boolean,
    val supersedes: String?,
    val invocationAt: Long,
    val createdAt: Long,
    val anchor: Anchor?,
  )

  data class Last(val id: String, val state: String, val error: String?, val copied: Boolean)

  data class Section(val current: Draft?, val parked: List<Draft>, val last: Last?, val foreground: String?) {
    companion object { val EMPTY = Section(null, emptyList(), null, null) }
  }

  enum class Phase { Proposed, Inserting, Failed, Rewriting }

  /** What the card shows. [error] is a broker code (the card maps it to words, [message]). */
  data class Card(val draft: Draft, val phase: Phase, val error: String?, val copied: Boolean, val shownAt: Long, val insertAt: Long = 0)

  data class Params(val insertMode: String = "paste", val parkMinutes: Int = 10, val idleDismissMs: Long = 120_000)

  data class State(
    val card: Card? = null,
    /** Drafts that already popped, parked or were dismissed: never popped again by themselves. */
    val settled: Set<String> = emptySet(),
    val lastTouch: Long = 0,
    val armedPkg: String? = null,
    val armedAt: Long = 0,
    val section: Section = Section.EMPTY,
    /** The card [imeFor] was last seen with these keyboard heights (px), per source ([Event.Ime]). */
    val imeFor: String? = null,
    val ime: Map<String, Int> = emptyMap(),
  )

  sealed interface Event {
    data class Feed(val section: Section) : Event
    data object Tick : Event
    data object TapInsert : Event
    data object TapRewrite : Event
    data object Swipe : Event
    /** The user invoked Taku on a field of [pkg] (FieldEligibility ran): a parked draft for it may come back. */
    data class Armed(val pkg: String) : Event
    /** The user touched the card (any press): resets the idle timer. */
    data object Touch : Event
    /** The broker refused an action outright (gateway error, busy, closed): the card says why and offers 重试. */
    data class Refused(val draftId: String, val code: String) : Event
    /**
     * The keyboard's height as one [source] sees it (the card window's IME insets, the input method's visible
     * height): the first reading for a card is its baseline, a later different one re-anchors the card.
     */
    data class Ime(val source: String, val height: Int) : Event
  }

  sealed interface Effect {
    data class Insert(val draftId: String, val mode: String) : Effect
    data class Rewrite(val draftId: String) : Effect
    data class Park(val draftId: String, val minutes: Int) : Effect
    data class Probe(val draftId: String) : Effect
    /** Probe again where the card's field and the keyboard are now (the runtime waits for the keyboard to settle). */
    data class Reanchor(val draftId: String) : Effect
    data class Hint(val inserted: Boolean) : Effect
  }

  /** Why the card shows an error line; the card maps each to its words (fusion_field_strings.xml). */
  enum class Reason { Copied, TargetChanged, Ambiguous, NotWritable, Readback, Busy, Timeout, RewriteTimeout, RewriteUnavailable, Other }

  /** The words for a broker code. `FIELD_COPIED` (or [copied]): the text is on the clipboard for a long-press paste. */
  fun reason(code: String?, copied: Boolean): Reason? = when {
    copied || code == "FIELD_COPIED" -> Reason.Copied
    code == null -> null
    code == "FIELD_TARGET_CHANGED" || code == "FIELD_NO_WINDOW" || code == "FIELD_WINDOW_AMBIGUOUS" || code == "FIELD_PASSWORD" -> Reason.TargetChanged
    code == "FIELD_AMBIGUOUS" -> Reason.Ambiguous
    code == "FIELD_NOT_WRITABLE" || code == "FIELD_TOO_LONG" || code == "FIELD_TREE_LIMIT" || code == "FIELD_SENSITIVE_APP" -> Reason.NotWritable
    code == "FIELD_READBACK_UNVERIFIED" || code == "FIELD_STATE_UNVERIFIED" -> Reason.Readback
    code == "FIELD_HELPER_BUSY" || code == "FIELD_DRAFT_BUSY" -> Reason.Busy
    code == "FIELD_TIMEOUT" -> Reason.Timeout
    code == "FIELD_REWRITE_TIMEOUT" -> Reason.RewriteTimeout
    code == "FIELD_REWRITE_UNAVAILABLE" -> Reason.RewriteUnavailable
    else -> Reason.Other
  }

  fun reduce(state: State, event: Event, now: Long, params: Params): Pair<State, List<Effect>> {
    val effects = ArrayList<Effect>()
    var s = state
    when (event) {
      is Event.Feed -> s = onFeed(s.copy(section = event.section), now, params, effects)
      Event.Tick -> s = onTick(s, now, params, effects)
      Event.Touch -> if (s.card != null) s = s.copy(lastTouch = now)
      Event.TapInsert -> {
        val card = s.card
        if (card != null && (card.phase == Phase.Proposed || card.phase == Phase.Failed)) {
          effects += Effect.Insert(card.draft.id, params.insertMode)
          s = s.copy(card = card.copy(phase = Phase.Inserting, error = null, copied = false, insertAt = now), lastTouch = now)
        }
      }
      Event.TapRewrite -> {
        val card = s.card
        if (card != null && (card.phase == Phase.Proposed || card.phase == Phase.Failed) && card.draft.conversationId.isNotEmpty()) {
          effects += Effect.Rewrite(card.draft.id)
          s = s.copy(card = card.copy(phase = Phase.Rewriting, error = null), lastTouch = now)
        }
      }
      Event.Swipe -> {
        val card = s.card
        if (card != null && card.phase != Phase.Inserting) s = leave(s, card, params, effects)
      }
      is Event.Refused -> {
        val card = s.card
        if (card != null && card.draft.id == event.draftId && (card.phase == Phase.Inserting || card.phase == Phase.Rewriting)) {
          s = s.copy(card = card.copy(phase = Phase.Failed, error = event.code, copied = false))
        }
      }
      is Event.Ime -> s = onIme(s, event, effects)
      is Event.Armed -> {
        s = s.copy(armedPkg = event.pkg, armedAt = now)
        val parked = s.section.parked.firstOrNull { it.pkg == event.pkg }
        if (s.card == null && parked != null) {
          s = s.copy(settled = s.settled - parked.id)
          effects += Effect.Probe(parked.id)
        }
      }
    }
    return s to effects
  }

  private fun onIme(state: State, event: Event.Ime, effects: MutableList<Effect>): State {
    val card = state.card ?: return state
    val id = card.draft.id
    if (state.imeFor != id) return state.copy(imeFor = id, ime = mapOf(event.source to event.height))
    val before = state.ime[event.source] ?: return state.copy(ime = state.ime + (event.source to event.height))
    if (before == event.height) return state
    // Mid-insert the helper holds the one UiAutomation connection: keep the old reading, so the next one after the
    // insert (failed: the card stays) still counts as a change.
    if (card.phase == Phase.Inserting) return state
    effects += Effect.Reanchor(id)
    return state.copy(ime = state.ime + (event.source to event.height))
  }

  private fun onFeed(state: State, now: Long, params: Params, effects: MutableList<Effect>): State {
    var s = state
    val section = s.section
    val card = s.card
    if (card != null) {
      val id = card.draft.id
      val same = section.current?.takeIf { it.id == id } ?: section.parked.firstOrNull { it.id == id }
      val successor = section.current?.takeIf { it.supersedes == id }
      when {
        successor != null -> {
          // A rewrite (or a newer proposal in the conversation) replaces the text in place; no new pop.
          s = s.copy(card = Card(successor, Phase.Proposed, null, false, card.shownAt), settled = s.settled + successor.id, lastTouch = now)
        }
        section.last?.id == id && section.last.state == "inserted" -> {
          effects += Effect.Hint(inserted = true)
          s = s.copy(card = null)
        }
        same == null -> {
          // Gone from the live set without being inserted (discarded elsewhere, superseded without a successor here).
          s = s.copy(card = null)
        }
        same.state == "failed" && card.phase != Phase.Rewriting ->
          s = s.copy(card = card.copy(draft = same, phase = Phase.Failed, error = same.error, copied = same.copied))
        same.state == "proposed" && card.phase == Phase.Rewriting ->
          s = s.copy(card = card.copy(draft = same, phase = Phase.Proposed, error = same.error))
        same.state == "proposed" && card.phase == Phase.Failed -> s = s.copy(card = card.copy(draft = same))
        same.state == "parked" -> s = s.copy(card = null)
        else -> s = s.copy(card = card.copy(draft = same))
      }
      val shown = s.card
      if (shown != null && section.foreground != null && section.foreground != shown.draft.pkg && shown.phase != Phase.Inserting) {
        s = leave(s, shown, params, effects)
      }
    }
    if (s.card == null) s = maybePop(s, now, params, effects)
    return s
  }

  private fun onTick(state: State, now: Long, params: Params, effects: MutableList<Effect>): State {
    var s = state
    val card = s.card
    if (card != null) {
      if (card.phase == Phase.Inserting && now - card.insertAt >= INSERT_WAIT_MS) {
        s = s.copy(card = card.copy(phase = Phase.Failed, error = "FIELD_TIMEOUT"))
      } else if (card.phase != Phase.Inserting && card.phase != Phase.Rewriting && params.idleDismissMs > 0
        && now - maxOf(s.lastTouch, card.shownAt) >= params.idleDismissMs) {
        s = leave(s, card, params, effects)
      }
    }
    if (s.card == null) s = maybePop(s, now, params, effects)
    return s
  }

  /** The card leaves and the draft parks (the -1 page shows it; Insert still works from there or on re-invocation). */
  private fun leave(state: State, card: Card, params: Params, effects: MutableList<Effect>): State {
    effects += Effect.Park(card.draft.id, params.parkMinutes)
    return state.copy(card = null, settled = state.settled + card.draft.id)
  }

  private fun maybePop(state: State, now: Long, params: Params, effects: MutableList<Effect>): State {
    val section = state.section
    // A parked draft the user came back for (Armed + a fresh probe of it).
    val armed = state.armedPkg?.takeIf { now - state.armedAt <= ARM_WINDOW_MS }
    if (armed != null) {
      val parked = section.parked.firstOrNull { it.pkg == armed && it.id !in state.settled }
      if (parked != null && parked.anchor != null && parked.anchor.at >= state.armedAt) {
        return if (parked.anchor.error == null && section.foreground.let { it == null || it == parked.pkg }) {
          state.copy(card = Card(parked, Phase.Proposed, null, false, now), settled = state.settled + parked.id, lastTouch = now, armedPkg = null)
        } else state.copy(settled = state.settled + parked.id, armedPkg = null)
      }
    }
    val d = section.current ?: return state
    if (d.id in state.settled) return state
    if (d.state != "proposed") return state
    val late = now - d.invocationAt > POP_WINDOW_MS
    val elsewhere = section.foreground != null && section.foreground != d.pkg
    val gone = d.anchor?.error != null
    if (late || elsewhere || gone) {
      // Not the moment: no pop, the draft waits on the -1 page.
      effects += Effect.Park(d.id, params.parkMinutes)
      return state.copy(settled = state.settled + d.id)
    }
    if (d.anchor == null && now - d.createdAt < ANCHOR_WAIT_MS) return state
    return state.copy(card = Card(d, Phase.Proposed, d.error, false, now), settled = state.settled + d.id, lastTouch = now)
  }

  // ---- the feed section ------------------------------------------------------------------------------------------

  /** The `field` section as delivered (null or garbage: empty). Never throws. */
  fun parse(raw: Any?): Section {
    val o = raw as? JSONObject ?: return Section.EMPTY
    return try {
      val parked = ArrayList<Draft>()
      (o.opt("parked") as? JSONArray)?.let { list -> for (i in 0 until list.length()) draft(list.opt(i))?.let { parked += it } }
      val last = (o.opt("last") as? JSONObject)?.let {
        val id = it.opt("draftId") as? String ?: return@let null
        Last(id, it.optString("state"), (it.opt("error") as? String), it.optBoolean("copied"))
      }
      Section(draft(o.opt("current")), parked, last, o.opt("foreground") as? String)
    } catch (_: Exception) {
      Section.EMPTY
    }
  }

  private fun draft(raw: Any?): Draft? {
    val o = raw as? JSONObject ?: return null
    val id = o.opt("draftId") as? String ?: return null
    val text = o.opt("text") as? String ?: return null
    val target = o.opt("target") as? JSONObject ?: return null
    val pkg = target.opt("pkg") as? String ?: return null
    val anchor = (o.opt("anchor") as? JSONObject)?.let {
      Anchor(it.optInt("fieldTop", -1), it.optInt("imeTop", -1), it.optInt("screenHeight", 0), it.opt("error") as? String, it.optLong("at"))
    }
    return Draft(id, o.optString("conversationId"), o.optString("state"), text, target.optString("app").ifBlank { pkg }, pkg,
      o.opt("error") as? String, o.optBoolean("copied"), o.opt("supersedes") as? String, o.optLong("invocationAt"),
      o.optLong("createdAt"), anchor)
  }
}
