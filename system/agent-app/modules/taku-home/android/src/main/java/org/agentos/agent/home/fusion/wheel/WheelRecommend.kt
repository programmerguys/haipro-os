// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import org.agentos.agent.home.fusion.core.FusionTarget
import org.json.JSONArray
import org.json.JSONObject

/** What the wheel may tell the model about the page under a hold: never a picture, never more than this. */
data class WheelFacts(val appName: String = "", val windowTitle: String = "", val visibleText: String = "") {
  /** Nothing to rank on: no request is sent for it. */
  val empty: Boolean get() = appName.isBlank() && windowTitle.isBlank() && visibleText.isBlank()
}

/**
 * The recommended slot of one hold. [item] is what the key shows and what a release on it does; [fallback] is the
 * layout's default. [item] differs from [fallback] only in [Phase.Recommended].
 */
data class RecSlot(
  val fallback: String,
  val item: String,
  val phase: Phase,
  /** Uptime ms after which an answer no longer counts; 0 when no request went out. */
  val deadlineMs: Long,
) {
  enum class Phase {
    /** No request was sent (no recommended key, nothing to rank on, or a wait of 0). */
    Default,
    /** A request is out and its answer may still be shown. */
    Waiting,
    /** The answer came in time and named a known item. */
    Recommended,
    /** The answer did not come in time; whatever comes later is dropped. */
    TimedOut,
    /** The request failed, or answered nothing usable. */
    Failed,
  }
}

/**
 * The model only ranks (contract §3.7, red line R9): after the finger is down and the layout is fixed, the wheel may
 * ask once which item the recommended slot should show. Everything here is a pure function of the slot and the
 * clock, so the four ways a recommendation can go wrong are each one line:
 *
 * - **late**: an answer after [RecSlot.deadlineMs], or after the slot left [RecSlot.Phase.Waiting], changes nothing;
 * - **failed**: [failed] keeps the default;
 * - **unknown**: an answer naming anything outside [WheelLayouts.ITEMS] keeps the default;
 * - **timeout**: [expired] at the deadline keeps the default and closes the slot.
 *
 * A recommendation changes one thing: which item the recommended key shows. It cannot move, add or remove a key
 * (the layout is not an input here), and nothing in this file runs an action.
 */
object WheelRecommend {
  /** Longest page text sent, code points. */
  const val TEXT_LIMIT = 700
  const val APP_LIMIT = 120
  const val TITLE_LIMIT = 200

  /** The slot before any request. */
  fun idle(layout: WheelLayout): RecSlot = RecSlot(layout.recDefault, layout.recDefault, RecSlot.Phase.Default, 0L)

  /**
   * The `fusion/wheel/recommend` arguments for this hold, or null when no request should go out: the layout has no
   * recommended key, the wait is 0 (the table turned recommendations off), or there is nothing to rank on. Of the
   * page it carries the app name, the window title and the first [TEXT_LIMIT] code points of its text; `waitMs`
   * tells the broker when nobody is waiting any more.
   */
  fun request(layout: WheelLayout, facts: WheelFacts?): JSONObject? {
    if (WheelKey.Rec !in layout.keys || layout.recommendWaitMs <= 0L || facts == null || facts.empty) return null
    return JSONObject().put("layout", layout.name).put("candidates", JSONArray(WheelLayouts.ITEMS))
      .put("default", layout.recDefault).put("waitMs", layout.recommendWaitMs)
      .put("app", FusionTarget.clip(facts.appName.trim(), APP_LIMIT))
      .put("title", FusionTarget.clip(facts.windowTitle.trim(), TITLE_LIMIT))
      .put("text", FusionTarget.clip(facts.visibleText.trim(), TEXT_LIMIT))
  }

  /** The slot once its request went out at [nowMs]. */
  fun waiting(layout: WheelLayout, nowMs: Long): RecSlot =
    RecSlot(layout.recDefault, layout.recDefault, RecSlot.Phase.Waiting, nowMs + layout.recommendWaitMs)

  /** The request answered [item] (null: the model named nothing) at [nowMs]. */
  fun answered(slot: RecSlot, item: String?, nowMs: Long): RecSlot = when {
    slot.phase != RecSlot.Phase.Waiting -> slot
    nowMs > slot.deadlineMs -> slot.copy(phase = RecSlot.Phase.TimedOut)
    item == null || item !in WheelLayouts.ITEMS -> slot.copy(phase = RecSlot.Phase.Failed)
    else -> slot.copy(item = item, phase = RecSlot.Phase.Recommended)
  }

  /** The request failed (no model, no network, the group is not installed). */
  fun failed(slot: RecSlot): RecSlot = if (slot.phase == RecSlot.Phase.Waiting) slot.copy(phase = RecSlot.Phase.Failed) else slot

  /** The clock reached [nowMs]; a slot still waiting past its deadline closes on its default. */
  fun expired(slot: RecSlot, nowMs: Long): RecSlot =
    if (slot.phase == RecSlot.Phase.Waiting && nowMs >= slot.deadlineMs) slot.copy(phase = RecSlot.Phase.TimedOut) else slot

  /** The item a `fusion/wheel/recommend` answer names: its `item` string, or null for anything else. */
  fun itemOf(answer: JSONObject?): String? = (answer?.opt("item") as? String)?.takeIf { it.isNotEmpty() }
}
