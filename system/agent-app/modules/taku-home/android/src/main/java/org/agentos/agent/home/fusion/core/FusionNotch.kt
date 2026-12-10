// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import org.json.JSONObject

/**
 * The notch as other Fusion parts use it (FM-1's NotchPart installs the real one). Until then every call is a
 * no-op and [state] says so, so a part that ships before FM-1 can already call [hint] safely.
 */
object FusionNotch {
  /** What NotchPart implements. */
  interface Impl {
    fun hint(text: String, cause: FusionSurfaces.Cause, plain: Boolean, permission: Boolean)
    fun state(): JSONObject
  }

  @Volatile var impl: Impl? = null

  /** One line on the notch (≤ hintMaxChars), only for causes the R1 matrix allows a hint for. */
  fun hint(text: String, cause: FusionSurfaces.Cause, plain: Boolean = false, permission: Boolean = false) {
    if (!FusionSurfaces.allowed(FusionSurfaces.Surface.Hint, cause)) throw IllegalStateException("FUSION_SURFACE_CAUSE: Hint may not appear for $cause")
    impl?.hint(text, cause, plain, permission)
  }

  fun state(): JSONObject = impl?.state() ?: JSONObject().put("installed", false).put("presentation", "idle")

  /** Unit tests only. */
  internal fun resetForTest() { impl = null }
}
