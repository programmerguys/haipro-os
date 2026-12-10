// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.agentos.agent.home.fusion.core.FusionTokens

/**
 * Geometry and hit-testing of the hold wheel (Fusion contract §2.4, FM-6A): five round keys on a circle concentric
 * with the Cancel / Keep talking arcs, in px of a [width]×[height] hold surface. Pure: no Android, no state.
 *
 * Like the arcs (`ui/assistant/VoiceHold.kt` `VoiceArcs`) everything is drawn on a 412 dp wide board and scaled by
 * `width / 412`, anchored to the bottom edge: the shared centre is 274.35 board dp below the surface. The keys sit
 * at radius 563.7, 8.13° apart around straight up; the arcs at 483.7.
 *
 * Hit-testing answers one key or none, and never a key where the arcs can answer:
 *
 * - A point within [ARC_REACH] of the arcs' circle (their 64 dp stroke plus the 16 dp slop `AssistantSession.moveHold`
 *   gives them), or anywhere inside that circle, is never a key. The session publishes the arcs' zone for every
 *   move whatever the wheel says, so a key reaching into that band would light a key and an arc at once. The
 *   band ends exactly where the drawn keys begin (563.7 − 32 = 483.7 + 48), so a key keeps its whole face.
 * - Otherwise the key whose centre is nearest, when it is within [HIT_RADIUS] (42 dp: the 32 dp face plus 10 dp of
 *   forgiveness at the sides and the top). Neighbouring hit discs overlap by 4 dp; nearest centre splits them down
 *   the middle.
 */
class VoiceWheel(val width: Float, val height: Float) {
  /** Px per board dp. */
  val unit: Float = width / FRAME_WIDTH
  val centerX: Float = width / 2f
  val centerY: Float = height + CENTER_BELOW * unit
  /** Radius of a key's drawn face, px. */
  val keyRadius: Float = KEY / 2f * unit
  val hitRadius: Float = HIT_RADIUS * unit
  /**
   * Distance from the centre up to which the arcs own the finger, px: their reach and a twentieth of a pixel more,
   * so float rounding can never leave a point that both the arcs and a key answer.
   */
  val arcReach: Float = (ARC_RADIUS + ARC_REACH) * unit + 0.05f

  private val xs = FloatArray(KEYS) { centerX + RADIUS * unit * cos(angle(it) * RADIANS) }
  private val ys = FloatArray(KEYS) { centerY + RADIUS * unit * sin(angle(it) * RADIANS) }

  /** Centre of key [index] (0 = leftmost), px. */
  fun keyX(index: Int): Float = xs[index]
  fun keyY(index: Int): Float = ys[index]

  /** The key under ([x], [y]), 0 … 4 from the left, or [NONE]. */
  fun keyAt(x: Float, y: Float): Int {
    if (!x.isFinite() || !y.isFinite()) return NONE
    if (hypot(x - centerX, y - centerY) <= arcReach) return NONE
    var best = NONE
    var bestDistance = hitRadius
    for (i in 0 until KEYS) {
      val distance = hypot(x - xs[i], y - ys[i])
      if (distance <= bestDistance) { best = i; bestDistance = distance }
    }
    return best
  }

  companion object {
    const val NONE = -1
    /** The board the arcs and the wheel are drawn on, dp. */
    val FRAME_WIDTH: Float = FusionTokens.Size.Arc.centerX.value * 2f
    val FRAME_HEIGHT: Float = FusionTokens.Size.Arc.frameHeight.value
    val CENTER_BELOW: Float = FusionTokens.Size.Arc.centerYBelowFrame.value
    val ARC_RADIUS: Float = FusionTokens.Size.Arc.radius.value
    val RADIUS: Float = FusionTokens.Size.Wheel.radius.value
    val STEP_DEGREES: Float = FusionTokens.Size.Wheel.stepDegrees
    const val KEYS = 5
    val KEY: Float = FusionTokens.Size.Wheel.key.value
    val HIT_RADIUS: Float = FusionTokens.Size.Wheel.hitRadius.value
    /**
     * How far from their circle the arcs answer a held finger, board dp: half of `VoiceArcs.stroke` (64) plus the
     * slop `AssistantSession.moveHold` passes (16). `VoiceWheelTest` pins it to the real `VoiceArcs.zone`.
     */
    const val ARC_REACH = 48f
    private const val RADIANS = (PI / 180.0).toFloat()

    /** Direction of key [index] from the shared centre, degrees with screen y down (−90 is straight up). */
    fun angle(index: Int): Float = -90f + (index - (KEYS - 1) / 2f) * STEP_DEGREES

    /** Centre of key [index] on the 412 × 917 board, dp: the design board's `keyPos`. */
    fun boardKey(index: Int): Pair<Float, Float> {
      val a = angle(index) * RADIANS
      return (FRAME_WIDTH / 2f + RADIUS * cos(a)) to (FRAME_HEIGHT + CENTER_BELOW + RADIUS * sin(a))
    }
  }
}
