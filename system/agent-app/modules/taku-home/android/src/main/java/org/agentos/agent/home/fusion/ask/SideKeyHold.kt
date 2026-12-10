// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import org.agentos.agent.home.fusion.core.FusionSnapshot

/**
 * "Release to send" for the side key (Fusion contract §2.7.4, FM-2): a pure state machine, no Android, every time
 * passed in, so the 300 ms decision and the hold's lifetime test on the JVM.
 *
 * | When | What |
 * | --- | --- |
 * | the ask bar opens for a side-key invocation ([Event.Open]) | wait [Params.decideMs] |
 * | the key is released before then (an edge in the feed) | text mode: nothing to do, the keyboard is already up |
 * | the key is still held at the decision | [Effect.StartVoice]: dictation into the bar (waveform + live transcript) |
 * | the key is released while held | [Effect.FinishVoice]: stop, recognise, then the driver sends the bar's text |
 * | [Params.maxMs] of holding | [Effect.FinishVoice] (forced end) |
 * | screen off, the bar closed or lost focus ([Event.Interrupted]) | [Effect.CancelVoice] while holding; nothing else |
 * | the key cannot be read (no `sidekey` section, `hold` off) | released: text mode, exactly today's behaviour |
 * | the key stops being readable while held | [Effect.CancelVoice]: an interruption, nothing half-said is sent |
 *
 * A press belongs to this invocation only when it went down at most [PRESS_WINDOW_MS] before the bar opened (the
 * system's long-press timeout plus the assistant's start) and has not been released since; anything else is treated
 * as released. Edges are ordered by the feed's `edge` counter: an older or repeated snapshot changes nothing, so a
 * duplicate release can never finish twice, and a second [Event.Open] for the same invocation (Activity recreated,
 * `onNewIntent`) never starts a second recording.
 */
class SideKeyHold {
  enum class Phase { Idle, Deciding, Text, Holding, Done }

  data class Params(val hold: Boolean, val decideMs: Long, val maxMs: Long)

  data class State(
    val phase: Phase = Phase.Idle,
    val invocation: String? = null,
    val openedWall: Long = 0,
    val decideAt: Long = 0,
    val holdingSince: Long = 0,
    val maxMs: Long = 0,
    /** The newest `edge` seen; older snapshots are ignored. */
    val edge: Long = -1,
    val key: FusionSnapshot.SideKey? = null,
    /** Why the last hold ended (`released`, `forced`, `interrupted`, `unreadable`), for `fusion/state`. */
    val ended: String? = null,
  )

  sealed interface Event {
    /** The ask bar opened for [invocation]; [nowElapsed] / [nowWall] at that moment; [key] the feed's section now. */
    data class Open(val invocation: String, val nowElapsed: Long, val nowWall: Long, val key: FusionSnapshot.SideKey?, val params: Params) : Event
    /** A new feed snapshot's `sidekey` section (null: the broker cannot read the key). */
    data class Key(val key: FusionSnapshot.SideKey?, val nowElapsed: Long) : Event
    data class Tick(val nowElapsed: Long) : Event
    /** Screen off, the bar closed, or the bar's window lost focus. */
    data object Interrupted : Event
    /** The recording ended on its own (failed, cancelled elsewhere): nothing left to finish. */
    data object VoiceEnded : Event
  }

  sealed interface Effect {
    data object StartVoice : Effect
    data class FinishVoice(val reason: String) : Effect
    data object CancelVoice : Effect
    /** Call back with a [Event.Tick] at [atElapsed]. */
    data class Schedule(val atElapsed: Long) : Effect
  }

  /** Written on the main thread only; read from the Agent port's binder thread. */
  @Volatile var state = State()
    private set

  fun on(event: Event): List<Effect> {
    val (next, effects) = reduce(state, event)
    state = next
    return effects
  }

  companion object {
    /** How long before the bar opened a press may have started and still be this invocation's press. */
    const val PRESS_WINDOW_MS = 5_000L

    /** Whether [key] shows the side key held now, for a bar opened at [openedWall]. */
    fun heldFor(key: FusionSnapshot.SideKey?, openedWall: Long): Boolean =
      key != null && key.down && key.downAt >= openedWall - PRESS_WINDOW_MS && key.upAt < key.downAt

    fun reduce(state: State, event: Event): Pair<State, List<Effect>> = when (event) {
      is Event.Open -> open(state, event)
      is Event.Key -> key(state, event)
      is Event.Tick -> tick(state, event.nowElapsed)
      Event.Interrupted -> when (state.phase) {
        Phase.Holding -> state.copy(phase = Phase.Done, ended = "interrupted") to listOf(Effect.CancelVoice)
        Phase.Deciding -> state.copy(phase = Phase.Done, ended = "interrupted") to emptyList()
        else -> state to emptyList()
      }
      Event.VoiceEnded -> if (state.phase == Phase.Holding) state.copy(phase = Phase.Done, ended = "voice-ended") to emptyList()
        else state to emptyList()
    }

    private fun open(state: State, e: Event.Open): Pair<State, List<Effect>> {
      // The same invocation again (recreated Activity, onNewIntent): one decision, one recording per invocation.
      if (e.invocation == state.invocation && state.phase != Phase.Idle) return state to emptyList()
      val cancelOld = if (state.phase == Phase.Holding) listOf(Effect.CancelVoice) else emptyList()
      val base = State(invocation = e.invocation, openedWall = e.nowWall, maxMs = e.params.maxMs,
        edge = e.key?.edge ?: -1, key = e.key)
      if (!e.params.hold || !heldFor(e.key, e.nowWall)) return base.copy(phase = Phase.Text) to cancelOld
      val decideAt = e.nowElapsed + e.params.decideMs.coerceAtLeast(0)
      return base.copy(phase = Phase.Deciding, decideAt = decideAt) to cancelOld + Effect.Schedule(decideAt)
    }

    private fun key(state: State, e: Event.Key): Pair<State, List<Effect>> {
      val k = e.key
      if (k == null) {
        // The broker lost the key. Before the decision it reads as released (text mode). While holding, the release
        // never comes, so the user's speech has no known end: an interruption, cancelled, never sent half-said.
        return when (state.phase) {
          Phase.Deciding -> state.copy(phase = Phase.Text, key = null) to emptyList()
          Phase.Holding -> state.copy(phase = Phase.Done, key = null, ended = "unreadable") to listOf(Effect.CancelVoice)
          else -> state.copy(key = null) to emptyList()
        }
      }
      if (k.edge <= state.edge && state.key != null) return state to emptyList() // older or repeated snapshot
      val next = state.copy(edge = maxOf(state.edge, k.edge), key = k)
      val held = heldFor(k, state.openedWall)
      return when (state.phase) {
        Phase.Deciding -> if (held) tick(next, e.nowElapsed) else next.copy(phase = Phase.Text) to emptyList()
        Phase.Holding -> if (held) next to emptyList()
          else next.copy(phase = Phase.Done, ended = "released") to listOf(Effect.FinishVoice("released"))
        else -> next to emptyList()
      }
    }

    private fun tick(state: State, now: Long): Pair<State, List<Effect>> = when (state.phase) {
      Phase.Deciding -> when {
        now < state.decideAt -> state to emptyList()
        heldFor(state.key, state.openedWall) -> {
          val until = now + state.maxMs
          state.copy(phase = Phase.Holding, holdingSince = now) to listOf(Effect.StartVoice, Effect.Schedule(until))
        }
        else -> state.copy(phase = Phase.Text) to emptyList()
      }
      Phase.Holding -> if (now - state.holdingSince >= state.maxMs)
        state.copy(phase = Phase.Done, ended = "forced") to listOf(Effect.FinishVoice("forced"))
        else state to emptyList()
      else -> state to emptyList()
    }
  }
}
