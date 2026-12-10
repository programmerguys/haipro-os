// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import androidx.compose.animation.core.Easing

/**
 * Durations and curves for Fusion surfaces (contract §2.5), with the reduced-motion rule applied: when the system
 * animator scale is 0 (or animators are off) nothing sweeps, flashes become a plain colour change held 550 ms, and
 * enter / exit lose their movement and become a 120 ms fade. Exits run at 0.7× their entrance.
 */
object FusionMotion {
  data class Spec(val durationMs: Int, val easing: Easing?, val distanceDp: Int, val delayMs: Int = 0)

  fun enter(durationMs: Int, easing: Easing, reduced: Boolean, distanceDp: Int = FusionTokens.Timing.riseDistance, delayMs: Int = 0): Spec =
    if (reduced) Spec(FusionTokens.Timing.reducedFade, null, 0) else Spec(durationMs, easing, distanceDp, delayMs)

  fun exit(enter: Spec, reduced: Boolean): Spec =
    if (reduced) Spec(FusionTokens.Timing.reducedFade, null, 0)
    else Spec((enter.durationMs * FusionTokens.Timing.exitFactor).toInt(), enter.easing, enter.distanceDp)

  /** The input bar rising (300 ms, drawer curve, 24 dp). */
  fun barRise(reduced: Boolean) = enter(FusionTokens.Timing.barRise, FusionTokens.Motion.drawer, reduced)

  /** Draft bubble and share card rising (320 ms, drawer curve, 24 dp). */
  fun sheetRise(reduced: Boolean) = enter(FusionTokens.Timing.sheetRise, FusionTokens.Motion.drawer, reduced)

  /** Whether the line may sweep (never under reduced motion: it stays full width). */
  fun lineSweeps(reduced: Boolean) = !reduced

  /** Flash timing: hold the colour, then blend back; under reduced motion only the hold. */
  fun flash(reduced: Boolean): Pair<Int, Int> =
    if (reduced) FusionTokens.Timing.reducedFlashHold to 0
    else FusionTokens.Timing.flashHold to (FusionTokens.Timing.flash - FusionTokens.Timing.flashHold)

  /** Reduced motion from the system: animator duration scale 0, or animators disabled. */
  fun reduced(animatorScale: Float, animatorsEnabled: Boolean): Boolean = !animatorsEnabled || animatorScale == 0f
}
