// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.agentos.agent.home.fusion.core.FusionShadow
import org.agentos.agent.home.fusion.core.FusionTokens

/** The colours of the wheel's keys in one appearance (contract §2.2: `arc*`, `text*`, `brand`, `page`, `shadowCard`). */
internal data class WheelPalette(
  /** A key's face: translucent, so the veiled page behind reads through it like frosted glass. */
  val key: Color,
  /** The 1 dp line just inside a key's edge. */
  val rim: Color,
  /** The face of the key under the finger. */
  val keyOn: Color,
  val icon: Color,
  val iconOn: Color,
  val label: Color,
  val labelOn: Color,
  /** The recommended key's dot and the ring that separates it from the key. */
  val dot: Color,
  val dotRing: Color,
  val shadow: List<FusionShadow>,
)

/**
 * Light or dark for the keys. The contract (§2.1) lets surfaces over other apps follow the system dark mode, but the
 * wheel does not own its backdrop: it sits on the hold page's veil, which `VoiceHoldOverlay` draws in Home's theme
 * (light only today). Keys in the dark palette (white at 10 %) on that light veil would be invisible, so the keys
 * take the appearance of the veil they are drawn on, and turn dark by themselves the day the hold page does.
 */
internal object WheelStyle {
  val light = with(FusionTokens.Light) {
    WheelPalette(arc, arcRim, arcOn, arcText, arcOnText, text2, text, brand, page, FusionTokens.LightShadow.card)
  }
  val dark = with(FusionTokens.Dark) {
    WheelPalette(arc, arcRim, arcOn, arcText, arcOnText, text2, text, brand, page, FusionTokens.DarkShadow.card)
  }

  /** True when [veil] (the hold page's fade colour) is a dark one. */
  fun isDark(veil: Color): Boolean = veil.luminance() < 0.5f

  fun forVeil(veil: Color): WheelPalette = if (isDark(veil)) dark else light
}
