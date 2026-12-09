// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.minusone

import com.haipro.live.policy.Builtins
import com.haipro.live.policy.PortSpec

/**
 * The frozen side of the `home.minusone.ime-focus` policy port (spec §1.3, §1.8): its PortSpec and built-in table
 * (both generated into the kernel's `Builtins` from `spec/live-policy/`), and the names [ImeFocusProxy] and
 * [ImeFocusInvariants] use. Events and ops are mechanism; which op runs for which event is the table's business.
 */
object ImeFocusPort {
  const val ID = "home.minusone.ime-focus"

  val SPEC: PortSpec = PortSpec.parse(Builtins.port(ID))

  /** The built-in table (equivalent to this class's Kotlin before A2, i.e. #143). A fresh copy on every read. */
  val BUILTIN: ByteArray get() = Builtins.table(ID)

  // Events (PortSpec "events"); the proxy's eight methods map one to one.
  const val REMOTE_IME_REQUEST = "remoteImeRequest"
  const val IME_INSETS = "imeInsets"
  const val HOST_WINDOW_FOCUS = "hostWindowFocus"
  const val HOST_ATTACHED = "hostAttached"
  const val HOST_DETACHED = "hostDetached"
  const val HOST_ACTIVE = "hostActive"
  const val SHELL_VISIBLE = "shellVisible"
  const val SURFACE_LOST = "surfaceLost"

  // Ops (PortSpec "ops"), performed through ImeFocusProxy.Port.
  const val GRANT = "grantEmbeddedFocus"
  const val REVOKE = "revokeEmbeddedFocus"
  const val HIDE = "hideIme"
  const val REPORT = "reportImeShown"

  // Host-invariant fault codes (ImeFocusInvariants), as they appear in receipts.
  const val IME_STUCK_GRANT = "IME_STUCK_GRANT"
  const val IME_FLAP = "IME_FLAP"

  internal val E_REMOTE_IME_REQUEST = index(REMOTE_IME_REQUEST)
  internal val E_IME_INSETS = index(IME_INSETS)
  internal val E_HOST_WINDOW_FOCUS = index(HOST_WINDOW_FOCUS)
  internal val E_HOST_ATTACHED = index(HOST_ATTACHED)
  internal val E_HOST_DETACHED = index(HOST_DETACHED)
  internal val E_HOST_ACTIVE = index(HOST_ACTIVE)
  internal val E_SHELL_VISIBLE = index(SHELL_VISIBLE)
  internal val E_SURFACE_LOST = index(SURFACE_LOST)

  init {
    for (op in listOf(GRANT, REVOKE, HIDE, REPORT)) check(SPEC.opIndex(op) >= 0) { "$ID has no op $op" }
  }

  private fun index(event: String): Int {
    val i = SPEC.eventIndex(event)
    check(i >= 0) { "$ID has no event $event" }
    return i
  }
}
