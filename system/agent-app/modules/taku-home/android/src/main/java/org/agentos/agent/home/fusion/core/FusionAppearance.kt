// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

/**
 * Light or dark for one Fusion surface (contract §2.1, port `fusion.appearance.params`). Surfaces drawn over other
 * apps follow the system dark mode by default; [Surface.MinusOne] followed the chat's own appearance setting on the
 * -1 page, which is gone (the Agent is the standalone conversation Activity): it stays only because the port's
 * `minusOne` param is part of the live kernel's builtin ABI. Things on the notch are black in both.
 */
object FusionAppearance {
  enum class Surface { OverApp, MinusOne, Notch }
  enum class Theme { Light, Dark }

  /**
   * [overApp] / [minusOne] are the port's values (`system|light|dark`, `chat|system|light|dark`); an unknown value
   * falls back to the built-in rule.
   */
  fun resolve(surface: Surface, systemDark: Boolean, chatDark: Boolean, overApp: String = "system", minusOne: String = "chat"): Theme =
    when (surface) {
      Surface.Notch -> Theme.Dark
      Surface.OverApp -> when (overApp) {
        "light" -> Theme.Light
        "dark" -> Theme.Dark
        else -> if (systemDark) Theme.Dark else Theme.Light
      }
      Surface.MinusOne -> when (minusOne) {
        "light" -> Theme.Light
        "dark" -> Theme.Dark
        "system" -> if (systemDark) Theme.Dark else Theme.Light
        else -> if (chatDark) Theme.Dark else Theme.Light
      }
    }

  /** Same, with the port read from [policy]. */
  fun resolve(surface: Surface, systemDark: Boolean, chatDark: Boolean, policy: FusionPolicy): Theme {
    val params = policy.params(FusionPolicy.APPEARANCE_PARAMS)
    return resolve(surface, systemDark, chatDark, params.text("overApp"), params.text("minusOne"))
  }
}
