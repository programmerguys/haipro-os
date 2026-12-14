package org.agentos.agent.home.design

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** Role colours from docs/live-os/home-design/tokens.json, scoped to the one-screen Home. */
@Immutable
internal data class SingleHomeInk(
  val clock: Color, val ink: Color, val surface: Color, val muted: Color, val soft: Color,
  val glass: Color, val action: Color, val onAction: Color, val signal: Color, val alert: Color,
) {
  val background get() = surface

  companion object {
    val light = SingleHomeInk(
      clock = Color(0xFF17283E), ink = Color(0xFF161A21), surface = Color(0xFFF9FAFC),
      muted = Color(0xFF58626E), soft = Color(0xFFECEFF4), glass = Color(0xEDFFFFFF),
      action = Color(0xFF1B1D21), onAction = Color(0xFFFFFFFF), signal = Color(0xFFED7440), alert = Color(0xFFA64113),
    )
    val dark = SingleHomeInk(
      clock = Color(0xFFF9FBFF), ink = Color(0xFFF5F8FB), surface = Color(0xFF20262F),
      muted = Color(0xFFB8C3D1), soft = Color(0xFF313945), glass = Color(0xF21D222C),
      action = Color(0xFFF9FAFC), onAction = Color(0xFF181B20), signal = Color(0xFFED7440), alert = Color(0xFFFFB38E),
    )

    fun of(dark: Boolean) = if (dark) this.dark else light
  }
}
