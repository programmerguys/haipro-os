// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.agentos.agent.home.assistant.VoiceGesture
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.json.JSONObject

/** The wheel of one hold: the layout it was given when the hold began, and what its recommended slot shows. */
data class WheelHold(
  val gestureId: String,
  val layout: WheelLayout,
  val slot: RecSlot,
  val where: WheelWhere,
  /** Uptime ms when the wheel was decided; the keys appear [WheelController.APPEAR_AFTER_MS] later. */
  val startedAtMs: Long,
)

/** The hold gesture as the wheel sees it (`AssistantSession.gesture`). */
data class WheelGesture(
  val id: String,
  /** `system` (the navigation handle, or an Agent replaying it), `desktop` or `agent`. */
  val source: String,
  /** A finger is down on it. */
  val held: Boolean,
  /** The hold already has a job: it was started over a scanned menu. */
  val menu: Boolean = false,
)

/**
 * Decides and holds the wheel of the current hold (contract §3.7). Main thread only, like the assistant session
 * that calls it; [hold] may be read from any thread.
 *
 * - **Where it appears.** Only for a hold that came in through the system navigation handle (`source == system`),
 *   that has no other job (not a menu hold), and whose layout the policy table does not answer `none` for. On
 *   Taku's desktop the built-in table says `none`: only the two arcs.
 * - **Once per gesture.** The first move or frame of a gesture decides; the decision (a wheel, or none) then stands
 *   until that gesture ends, whatever tables are pushed meanwhile.
 * - **Recommendation.** With something to rank on, one request goes out when the wheel is decided. Its answer
 *   counts only before the layout's wait is over ([WheelRecommend]); the five keys never change.
 */
class WheelController(
  private val policy: () -> FusionPolicy,
  private val where: () -> WheelWhere,
  /** What is known about the page under gesture [id]; null when nothing is. */
  private val facts: (id: String) -> WheelFacts?,
  /** Asks `fusion/wheel/recommend` off the main thread and calls back on it: the answer, or null on failure. */
  private val recommend: (args: JSONObject, done: (JSONObject?) -> Unit) -> Unit,
  private val clock: () -> Long,
  /** Runs [block] on the main thread after [delayMs]. */
  private val later: (delayMs: Long, block: () -> Unit) -> Unit,
) {
  /** What the last release on a key did, for `fusion/state`. */
  data class Released(val gestureId: String, val key: String, val item: String?, val result: String, val atMs: Long)

  private val current = MutableStateFlow<WheelHold?>(null)
  val hold: StateFlow<WheelHold?> get() = current
  /** The gesture whose wheel (or lack of one) is already decided. */
  private var decided: String? = null
  private var geometry: VoiceWheel? = null
  @Volatile var lastReleased: Released? = null
    private set

  /** Follows [gesture]: decides a new held gesture's wheel, and takes the wheel away once it is no longer held. */
  fun sync(gesture: WheelGesture) {
    if (gesture.held) begin(gesture) else end(gesture.id)
  }

  /** The wheel of [gesture], decided now if this is the first the wheel sees of it. Null: only the two arcs. */
  fun begin(gesture: WheelGesture): WheelHold? {
    if (gesture.id.isEmpty()) return null
    if (gesture.id == decided) return current.value
    decided = gesture.id
    current.value = null
    if (!gesture.held || gesture.source != SOURCE_SYSTEM || gesture.menu) return null
    val place = where()
    // A policy read that throws must never reach the gesture: no wheel is always a safe answer.
    val layout = try { WheelLayouts.resolve(place, policy()) } catch (_: RuntimeException) { null } ?: return null
    val now = clock()
    val request = try { WheelRecommend.request(layout, facts(gesture.id)) } catch (_: RuntimeException) { null }
    val slot = if (request == null) WheelRecommend.idle(layout) else WheelRecommend.waiting(layout, now)
    // Red line R1: the wheel is a surface, and the only thing that may make it appear is the user's own hold.
    val hold = FusionSurfaces.show(FusionSurfaces.Surface.Wheel, FusionSurfaces.Cause.UserTouch) {
      WheelHold(gesture.id, layout, slot, place, now)
    }
    current.value = hold
    if (request != null) {
      recommend(request) { answer -> settle(gesture.id) { waiting ->
        if (answer == null) WheelRecommend.failed(waiting) else WheelRecommend.answered(waiting, WheelRecommend.itemOf(answer), clock())
      } }
      later(layout.recommendWaitMs) { settle(gesture.id) { waiting -> WheelRecommend.expired(waiting, clock()) } }
    }
    return hold
  }

  /** Gesture [id] is over (released, cancelled, latched, handed to Live Talk): its keys go. */
  fun end(id: String) {
    if (current.value?.gestureId == id) current.value = null
  }

  /** The key of [gesture]'s wheel under ([x], [y]) on a [width]×[height] surface, or null. No I/O. */
  fun keyAt(gesture: WheelGesture, x: Float, y: Float, width: Float, height: Float): String? {
    val hold = begin(gesture) ?: return null
    val wheel = geometry?.takeIf { it.width == width && it.height == height } ?: VoiceWheel(width, height).also { geometry = it }
    return hold.layout.keyAt(wheel.keyAt(x, y))?.id
  }

  /**
   * The action of a release that remembers [holdKey], or null when the release is not the wheel's (the arcs win,
   * another gesture, an unknown key). The wheel is over either way.
   */
  fun release(holdKey: String, gestureId: String, zone: VoiceGesture.Zone): WheelAction? {
    val action = WheelActions.decide(holdKey, current.value, gestureId, zone)
    end(gestureId)
    return action
  }

  fun released(gestureId: String, action: WheelAction, result: String) {
    lastReleased = Released(gestureId, action.key.id, (action as? WheelAction.Item)?.item, result, clock())
  }

  private fun settle(gestureId: String, next: (RecSlot) -> RecSlot) {
    val hold = current.value ?: return
    if (hold.gestureId != gestureId) return
    val slot = next(hold.slot)
    if (slot != hold.slot) current.value = hold.copy(slot = slot)
  }

  companion object {
    const val SOURCE_SYSTEM = "system"
    /** The keys start to appear this long after the arcs (contract §3.7). */
    const val APPEAR_AFTER_MS = 120L
  }
}
