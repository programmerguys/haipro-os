// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import com.haipro.live.policy.ParamsView
import org.agentos.agent.home.fusion.core.FusionSnapshot

/** What the notch shows now (contract §1.4), highest priority first. Times are elapsed-realtime ms. */
sealed interface Presentation {
  /** Nothing. */
  data object Idle : Presentation
  /** The 2 dp line: sweeping, or following [progress]; [solid] = a needs is held back (needsQuiet). */
  data class Line(val progress: Float?, val solid: Boolean) : Presentation
  /** The lit line after a result, with the icon-only capsule; until [untilElapsed], at most litMaxMs from [firstLitElapsed]. */
  data class Lit(val taskId: String, val untilElapsed: Long, val firstLitElapsed: Long) : Presentation
  /**
   * One line under the camera until [untilElapsed]; [plain] = no check mark (failures, refusals). [resume]: the lit
   * line this hint covered — its capsule stays, and it comes back (no second flash) if its own deadline is not past.
   */
  data class Hint(val text: String, val plain: Boolean, val untilElapsed: Long, val resume: Lit? = null) : Presentation
  /** The needs-you island card of [taskId]; [resume]: the lit line it pushed off (back when the card goes, if in time). */
  data class Needs(val taskId: String, val askId: String, val resume: Lit? = null) : Presentation
  /** The reply card the user opened from the lit capsule. */
  data class Card(val taskId: String) : Presentation
}

enum class FlashColor { Green, Red }

/** A flash of the line until [untilElapsed]: green when a result lights, red for a failure (contract §2.5). */
data class Flash(val color: FlashColor, val untilElapsed: Long)

/**
 * The reducer's whole memory. [queue]: needs tasks waiting for the one card. [shownNeeds]: asks that got a card
 * (never expanded again: the user answered, closed it or entered the chat). [litOnce]: tasks that lit, newest last
 * (each lights at most once; persisted in the `fusion.notch` cell). [settled]: ended tasks already judged on a
 * visible screen. [seenOpen]: tasks Home saw open (their end is news even if it came before [NotchContextSnapshot]
 * startWall). [reported]: "taskId kind" already sent to the broker's budget. [answered]: asks the user answered here
 * (the task keeps asking until the broker publishes the answer; it is not drawn again meanwhile).
 */
data class NotchState(
  val presentation: Presentation = Presentation.Idle,
  val flash: Flash? = null,
  val queue: List<String> = emptyList(),
  val shownNeeds: Set<String> = emptySet(),
  val litOnce: List<String> = emptyList(),
  val settled: Set<String> = emptySet(),
  val seenOpen: Set<String> = emptySet(),
  val reported: Set<String> = emptySet(),
  val answered: Set<String> = emptySet(),
  val snapshot: FusionSnapshot = FusionSnapshot.EMPTY,
)

/**
 * Local context the broker cannot know. [visibleThreads]: conversations on screen now (the chat, Home's own card).
 * [userBusy]: the user is holding to talk or has the input bar open. [startWall]: when this Home process started
 * (a result that ended before it, and that Home never saw running, is not news).
 */
data class NotchContextSnapshot(
  val visibleThreads: Set<String>,
  val locked: Boolean,
  val interactive: Boolean,
  val immersive: Boolean,
  val otherCardOpen: Boolean,
  val userBusy: Boolean,
  val nowElapsed: Long,
  val nowWall: Long,
  val startWall: Long = 0,
) {
  /** The screen can be seen and used: on and unlocked. */
  val visible: Boolean get() = interactive && !locked
}

sealed interface NotchEvent {
  data class Feed(val snapshot: FusionSnapshot) : NotchEvent
  /** The local context changed (lock, chat entered, a card opened); the context itself is the reduce argument. */
  data object Context : NotchEvent
  data object Tick : NotchEvent
  /** SystemUI expanded our lit capsule (the user tapped it). */
  data object TapCapsule : NotchEvent
  /** The user pressed [optionId] on the needs card. */
  data class Action(val optionId: String) : NotchEvent
  /** The user swiped the card away. */
  data object Dismissed : NotchEvent
  data class HintRequest(val text: String, val plain: Boolean, val permission: Boolean) : NotchEvent
  /** Our card is no longer expanded (tap outside, swipe up, opened the chat). */
  data object CardClosed : NotchEvent
}

sealed interface Effect {
  data object DrawLine : Effect
  data object ClearLine : Effect
  data object FlashGreen : Effect
  data object FlashRed : Effect
  data class ShowHint(val text: String, val plain: Boolean, val ms: Long) : Effect
  data class PostNeeds(val task: FusionSnapshot.Task) : Effect
  /** The lit capsule; [resumed]: posted again for a lit line coming back after a card (not a new light). */
  data class PostLitCapsule(val task: FusionSnapshot.Task, val resumed: Boolean = false) : Effect
  data object ExpandCard : Effect
  data object CollapseCard : Effect
  data class CancelIsland(val taskId: String) : Effect
  /** Tell the broker's ledger (`fusion/notch/shown`): kind needs / hint / silenced. */
  data class ReportShown(val taskId: String, val kind: String) : Effect
  data class Answer(val taskId: String, val askId: String, val optionId: String) : Effect
  data class OpenConversation(val threadId: String) : Effect
  /** Reduce again (with [NotchEvent.Tick]) at [atElapsed]. */
  data class Schedule(val atElapsed: Long) : Effect
}

/** `fusion.notch.params` (contract §3.1), typed. */
data class NotchParams(
  val doneLitMs: Long = 10_000,
  val doneDeferMaxMs: Long = 3_600_000,
  val litMaxMs: Long = 30_000,
  val hintMs: Long = 1_800,
  val hintPermissionMs: Long = 6_000,
  val hintMaxChars: Int = 24,
  val ackWindowMs: Long = 15_000,
  val hourLimit: Int = 2,
  val trustedOverlay: String = "auto",
) {
  companion object {
    val DEFAULT = NotchParams()

    fun from(view: ParamsView): NotchParams = NotchParams(
      doneLitMs = view.number("doneLitMs").toLong(), doneDeferMaxMs = view.number("doneDeferMaxMs").toLong(),
      litMaxMs = view.number("litMaxMs").toLong(), hintMs = view.number("hintMs").toLong(),
      hintPermissionMs = view.number("hintPermissionMs").toLong(), hintMaxChars = view.number("hintMaxChars").toInt().coerceAtLeast(1),
      ackWindowMs = view.number("ackWindowMs").toLong(), hourLimit = view.number("hourLimit").toInt(),
      trustedOverlay = view.text("trustedOverlay"),
    )
  }
}

/**
 * The notch state machine (contract §1.4, §2.7.1, §2.7.2), a pure function: no Android, no clock of its own (all time
 * comes in [NotchContextSnapshot]), so it is property-tested and replayed on the JVM. Rules:
 *
 * - Admission is the table only: every task is put through `fusion.notch.admission` ([admit]) on every reduce, with
 *   the inputs of [admissionInputs].
 * - One card at a time: a second needs waits in [NotchState.queue] as the solid line, and gets the card when the
 *   first is done with. A card the user closed is not expanded again (the solid line stays while it still asks).
 * - A result never opens a card by itself (R3): [Presentation.Card] only follows [NotchEvent.TapCapsule].
 * - An ended task is judged once, on a visible screen: on a dark or locked screen it waits (deferred), at most
 *   doneDeferMaxMs after it ended; lit at most once per task ([NotchState.litOnce]); a lit line lasts doneLitMs,
 *   extended by newer results to at most litMaxMs from its first light.
 * - Failures in the chat only flash red; outside a chat they are a hint (with budget) or a flash.
 */
object FusionNotchReducer {
  /** Budget left when hourLimit is 0 (unlimited). */
  const val UNLIMITED = 1_000_000
  private const val FLASH_MS = 1_000L
  private const val LIT_KEEP = 32

  fun reduce(
    state: NotchState,
    event: NotchEvent,
    context: NotchContextSnapshot,
    admit: (Map<String, Any>) -> String,
    params: NotchParams,
    decideTask: ((FusionSnapshot.Task, Map<String, Any>, Boolean) -> String)? = null,
  ): Pair<NotchState, List<Effect>> {
    val effects = ArrayList<Effect>()
    val now = context.nowElapsed
    // Judged as it was drawn: a flash it still held counts, even if it has expired by [now].
    val drewBefore = state.presentation is Presentation.Line || state.presentation is Presentation.Lit || state.flash != null
    var s = state
    var presentation = s.presentation

    // 1. The event itself.
    when (event) {
      is NotchEvent.Feed -> s = s.copy(snapshot = event.snapshot)
      NotchEvent.TapCapsule -> when (val p = presentation) {
        is Presentation.Lit -> presentation = Presentation.Card(p.taskId)
        // The capsule of a lit line stays on the island under a hint: tapping it opens its card.
        is Presentation.Hint -> p.resume?.let { presentation = Presentation.Card(it.taskId) }
        else -> Unit
      }
      is NotchEvent.Action -> (presentation as? Presentation.Needs)?.let { needs ->
        s = s.copy(answered = s.answered + needs.askId)
        effects += Effect.Answer(needs.taskId, needs.askId, event.optionId)
        effects += Effect.CollapseCard
        effects += Effect.CancelIsland(needs.taskId)
        presentation = needs.resume ?: Presentation.Idle // step 2 drops a lit line whose time is up
      }
      NotchEvent.Dismissed, NotchEvent.CardClosed -> when (val p = presentation) {
        is Presentation.Needs -> { effects += Effect.CancelIsland(p.taskId); presentation = p.resume ?: Presentation.Idle }
        is Presentation.Card -> { effects += Effect.CancelIsland(p.taskId); presentation = Presentation.Idle }
        else -> Unit
      }
      is NotchEvent.HintRequest -> if (presentation !is Presentation.Needs && presentation !is Presentation.Card) {
        val ms = if (event.permission) params.hintPermissionMs else params.hintMs
        val text = cut(event.text, params.hintMaxChars)
        if (text.isNotEmpty()) {
          presentation = Presentation.Hint(text, event.plain, now + ms, covered(presentation))
          effects += Effect.ShowHint(text, event.plain, ms)
        }
      }
      NotchEvent.Context, NotchEvent.Tick -> Unit
    }

    val tasks = s.snapshot.tasks.orEmpty()
    val byId = tasks.associateBy { it.id }
    val budgetLeft = budgetLeft(s.snapshot, params)

    // 2. What the current presentation no longer holds. A lit line or an open card whose task the table now says
    // `none` for (the all-`none` breaker table) goes at once, not at its deadline (only `none`: `needsQuiet` never
    // takes back a card that is already open).
    var flash = s.flash?.takeIf { it.untilElapsed > now }
    fun off(taskId: String): Boolean = byId[taskId]?.let { admit(admissionInputs(it, context, false, budgetLeft, params)) == "none" } ?: false
    fun litHolds(p: Presentation.Lit): Boolean {
      val task = byId[p.taskId]
      val inChat = task?.threadId != null && task.threadId in context.visibleThreads
      return p.untilElapsed > now && context.visible && !inChat && !off(p.taskId)
    }
    if (presentation is Presentation.Needs) {
      val p = presentation as Presentation.Needs
      val resume = p.resume?.takeIf(::litHolds)
      if (resume != p.resume) presentation = p.copy(resume = resume)
    }
    when (val p = presentation) {
      is Presentation.Hint -> {
        val resume = p.resume?.takeIf(::litHolds)
        presentation = when {
          p.untilElapsed > now -> if (resume == p.resume) p else p.copy(resume = resume)
          // The hint is over: the lit line it covered comes back for the rest of its 10 s, without a second flash.
          resume != null -> resume
          else -> Presentation.Idle
        }
      }
      is Presentation.Lit -> if (!litHolds(p)) {
        effects += Effect.CancelIsland(p.taskId)
        presentation = Presentation.Idle
      }
      is Presentation.Needs -> {
        val task = byId[p.taskId]
        val still = task != null && task.state == FusionSnapshot.State.Needs && task.needs?.askId == p.askId && !task.hidden &&
          !(task.threadId != null && task.threadId in context.visibleThreads) && !off(p.taskId)
        if (!still) {
          effects += Effect.CollapseCard
          effects += Effect.CancelIsland(p.taskId)
          presentation = p.resume ?: Presentation.Idle
        }
      }
      is Presentation.Card -> {
        val task = byId[p.taskId]
        if (task?.threadId != null && task.threadId in context.visibleThreads) {
          effects += Effect.CancelIsland(p.taskId)
          presentation = Presentation.Idle
        }
      }
      else -> Unit
    }

    // 3. Every task through the admission table.
    var lineCount = 0
    var lineProgress: Float? = null
    var solid = false
    val queue = ArrayList<String>()
    var needsCandidate: FusionSnapshot.Task? = null
    var litCandidate: FusionSnapshot.Task? = null
    var hintCandidate: Pair<FusionSnapshot.Task, Boolean>? = null // task, plain
    val shownNeeds = s.shownNeeds.toMutableSet()
    val settled = s.settled.toMutableSet()
    val seenOpen = s.seenOpen.toMutableSet()
    val reported = s.reported.toMutableSet()
    val litOnce = s.litOnce.toMutableList()
    val ourCard = presentation is Presentation.Needs || presentation is Presentation.Card
    fun report(taskId: String, kind: String) {
      if (reported.add("$taskId $kind")) effects += Effect.ReportShown(taskId, kind)
    }

    for (task in tasks) {
      val open = task.state == FusionSnapshot.State.Running || task.state == FusionSnapshot.State.Needs
      if (open) seenOpen += task.id
      val ownCard = (presentation as? Presentation.Needs)?.taskId == task.id
      val inputs = admissionInputs(task, context, ourCard && !ownCard, budgetLeft, params)
      val deferDone = task.state == FusionSnapshot.State.Done && task.group(context.nowWall) != null
      val out = decideTask?.invoke(task, inputs, deferDone) ?: admit(inputs)
      if (deferDone) {
        // Never enqueue a member result for a second display at unlock or after the group lease expires.
        settled += task.id
        continue
      }
      when (task.state) {
        FusionSnapshot.State.Running -> if (out == "line") {
          lineCount++
          lineProgress = task.progress?.let { (it.done.toFloat() / it.total).coerceIn(0.08f, 1f) }
        }
        FusionSnapshot.State.Needs -> {
          val askId = task.needs?.askId ?: continue
          if (askId in s.answered) continue
          when {
            ownCard -> Unit
            out == "needs" && askId !in shownNeeds && !ourCard && needsCandidate == null && context.visible -> needsCandidate = task
            out == "needs" || out == "needsQuiet" -> {
              solid = true
              if (askId !in shownNeeds) queue += task.id
              if (out == "needsQuiet" && budgetLeft < 1 && askId !in shownNeeds) report(task.id, "silenced")
            }
            else -> Unit
          }
        }
        FusionSnapshot.State.Done, FusionSnapshot.State.Failed -> {
          if (task.id in settled || task.id in litOnce) continue
          val fresh = task.id in seenOpen || task.updatedAt >= context.startWall
          if (!fresh || context.nowWall - task.updatedAt > params.doneDeferMaxMs) { settled += task.id; continue }
          if (!context.visible) continue // deferred: judged after the next unlock
          settled += task.id
          when (out) {
            "lit" -> if (litCandidate == null || task.updatedAt > litCandidate.updatedAt) litCandidate = task
            "hint" -> if (hintCandidate == null) hintCandidate = task to (task.state == FusionSnapshot.State.Failed)
            "flash" -> flash = Flash(FlashColor.Red, now + FLASH_MS).also { effects += Effect.FlashRed }
            else -> Unit
          }
        }
        FusionSnapshot.State.Stopped -> settled += task.id
      }
    }

    // 4. Choose by priority: Needs > Card > Hint > Lit > Line > Idle.
    if (presentation !is Presentation.Needs && presentation !is Presentation.Card && needsCandidate != null) {
      val task = needsCandidate
      val askId = task.needs!!.askId
      // A lit line the card pushes off waits under it and comes back for the rest of its time once the card goes.
      presentation = Presentation.Needs(task.id, askId, covered(presentation))
      shownNeeds += askId
      queue.remove(task.id)
      effects += Effect.PostNeeds(task)
      effects += Effect.ExpandCard
      report(task.id, "needs")
    }
    val hint = hintCandidate
    if (hint != null && presentation !is Presentation.Needs && presentation !is Presentation.Card) {
      val (task, plain) = hint
      val text = cut(task.resultText ?: task.title, params.hintMaxChars)
      if (text.isNotEmpty()) {
        presentation = Presentation.Hint(text, plain, now + params.hintMs, covered(presentation))
        effects += Effect.ShowHint(text, plain, params.hintMs)
        if (task.state == FusionSnapshot.State.Failed) report(task.id, "hint")
      }
    }
    val lit = litCandidate
    if (lit != null) {
      if (presentation !is Presentation.Idle && presentation !is Presentation.Lit && presentation !is Presentation.Line) {
        // A card or a hint is up: judge this result again on a later reduce (still bounded by doneDeferMaxMs).
        settled.remove(lit.id)
      } else {
        litOnce.remove(lit.id)
        litOnce += lit.id
        val first = (presentation as? Presentation.Lit)?.firstLitElapsed ?: now
        val until = minOf(now + params.doneLitMs, first + params.litMaxMs)
        val previous = (presentation as? Presentation.Lit)?.taskId
        if (previous != null && previous != lit.id) effects += Effect.CancelIsland(previous)
        presentation = Presentation.Lit(lit.id, until, first)
        effects += Effect.PostLitCapsule(lit)
        if (lit.state == FusionSnapshot.State.Failed) {
          flash = Flash(FlashColor.Red, now + FLASH_MS)
          effects += Effect.FlashRed
        } else {
          flash = Flash(FlashColor.Green, now + FLASH_MS)
          effects += Effect.FlashGreen
        }
      }
    }
    if (presentation is Presentation.Idle || presentation is Presentation.Line) {
      presentation = if (lineCount > 0 || solid) Presentation.Line(if (lineCount == 1 && !solid) lineProgress else null, solid)
      else Presentation.Idle
    }

    val next = s.copy(
      presentation = presentation, flash = flash, queue = queue, shownNeeds = shownNeeds.retainRecent(tasks),
      litOnce = litOnce.takeLast(LIT_KEEP), settled = settled.retainListed(tasks), seenOpen = seenOpen.retainListed(tasks),
      reported = reported.filterTo(HashSet()) { key -> byId.containsKey(key.substringBeforeLast(' ')) },
      answered = s.answered.filterTo(HashSet()) { ask -> tasks.any { it.needs?.askId == ask } },
    )
    // The island activity follows the presentation: one that no longer shows its task is taken away.
    val islandBefore = islandTask(state.presentation)
    if (islandBefore != null && islandBefore != islandTask(next.presentation)) effects += Effect.CancelIsland(islandBefore)
    // A lit line back from under a card: its capsule was taken off for the card, so it is posted again (no flash).
    val litAfter = next.presentation as? Presentation.Lit
    if (litAfter != null && islandBefore != litAfter.taskId && effects.none { it is Effect.PostLitCapsule }) {
      byId[litAfter.taskId]?.let { effects += Effect.PostLitCapsule(it, resumed = true) }
    }
    val drewAfter = drawsLine(next, now)
    if (drewAfter && !drewBefore) effects += Effect.DrawLine
    if (!drewAfter && drewBefore) effects += Effect.ClearLine
    nextDeadline(next, now)?.let { effects += Effect.Schedule(it) }
    return next to effects.distinct()
  }

  /** The lit line [presentation] shows or holds under a hint, if any. */
  private fun covered(presentation: Presentation): Presentation.Lit? = when (presentation) {
    is Presentation.Lit -> presentation
    is Presentation.Hint -> presentation.resume
    is Presentation.Needs -> presentation.resume
    else -> null
  }

  /** The task whose island activity a presentation shows (the lit capsule and its card are one activity). */
  fun islandTask(presentation: Presentation): String? = when (presentation) {
    is Presentation.Lit -> presentation.taskId
    is Presentation.Hint -> presentation.resume?.taskId
    is Presentation.Needs -> presentation.taskId
    is Presentation.Card -> presentation.taskId
    else -> null
  }

  /** The admission table's inputs for [task] (contract appendix B, port `fusion.notch.admission`). */
  fun admissionInputs(task: FusionSnapshot.Task, context: NotchContextSnapshot, cardOpen: Boolean, budgetLeft: Int, params: NotchParams): Map<String, Any> {
    val inChat = task.threadId != null && task.threadId in context.visibleThreads
    val result = task.resultText ?: ""
    return mapOf(
      "kind" to task.state.name.lowercase(),
      "inChat" to inChat,
      "ageMs" to (context.nowWall - task.startedAt).coerceAtLeast(0),
      // A task with a conversation shows its failure there; one without (a probe, a Mac run with no local thread)
      // has nowhere else to say it.
      "outsideChat" to (task.threadId == null),
      "ack" to task.ack,
      "tracked" to task.tracked,
      "short" to (result.isNotEmpty() && result.codePointCount(0, result.length) <= params.hintMaxChars),
      "budgetLeft" to budgetLeft.toLong(),
      "locked" to !context.visible,
      "immersive" to context.immersive,
      "cardOpen" to (cardOpen || context.otherCardOpen || context.userBusy),
      "hidden" to task.hidden,
    )
  }

  /** hourLimit (Home's policy; 0 = unlimited) minus what the broker counted this hour. */
  fun budgetLeft(snapshot: FusionSnapshot, params: NotchParams): Int =
    if (params.hourLimit <= 0) UNLIMITED else params.hourLimit - (snapshot.budget?.hourUsed ?: 0)

  /** Whether the line window has something to draw. */
  fun drawsLine(state: NotchState, nowElapsed: Long): Boolean =
    state.presentation is Presentation.Line || state.presentation is Presentation.Lit || (state.flash?.untilElapsed ?: 0) > nowElapsed

  /** The next time something expires without an outside event. */
  fun nextDeadline(state: NotchState, nowElapsed: Long): Long? {
    val times = ArrayList<Long>()
    when (val p = state.presentation) {
      is Presentation.Hint -> { times += p.untilElapsed; p.resume?.let { times += it.untilElapsed } }
      is Presentation.Lit -> times += p.untilElapsed
      else -> Unit
    }
    state.flash?.let { times += it.untilElapsed }
    return times.filter { it > nowElapsed }.minOrNull()
  }

  /** At most [max] code points; a longer text keeps max − 1 and ends in "…" (never a word cut off mid-way silently). */
  fun cut(text: String, max: Int): String {
    val trimmed = text.trim()
    val count = trimmed.codePointCount(0, trimmed.length)
    if (count <= max) return trimmed
    if (max <= 1) return "…"
    return trimmed.substring(0, trimmed.offsetByCodePoints(0, max - 1)).trimEnd() + "…"
  }

  private fun Set<String>.retainListed(tasks: List<FusionSnapshot.Task>): Set<String> {
    if (size <= 256) return this
    val ids = tasks.mapTo(HashSet()) { it.id }
    return filterTo(HashSet()) { it in ids }
  }

  private fun Set<String>.retainRecent(tasks: List<FusionSnapshot.Task>): Set<String> {
    if (size <= 256) return this
    val asks = tasks.mapNotNullTo(HashSet()) { it.needs?.askId }
    return filterTo(HashSet()) { it in asks }
  }
}
