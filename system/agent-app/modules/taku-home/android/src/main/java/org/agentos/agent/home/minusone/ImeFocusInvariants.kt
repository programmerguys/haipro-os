// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.minusone

import com.haipro.live.policy.FsmObserver
import org.agentos.agent.home.minusone.ImeFocusPort.HOST_ACTIVE
import org.agentos.agent.home.minusone.ImeFocusPort.HOST_DETACHED
import org.agentos.agent.home.minusone.ImeFocusPort.HOST_WINDOW_FOCUS
import org.agentos.agent.home.minusone.ImeFocusPort.IME_INSETS
import org.agentos.agent.home.minusone.ImeFocusPort.REMOTE_IME_REQUEST
import org.agentos.agent.home.minusone.ImeFocusPort.SHELL_VISIBLE
import org.agentos.agent.home.minusone.ImeFocusPort.SURFACE_LOST

/**
 * The floor under any `home.minusone.ime-focus` table (spec §1.8). Native and frozen: a hot table can change what
 * the keyboard does, never these. [ImeFocusProxy] feeds it every op it performs ([onOp], which also sees a table
 * switch's `resetOps`) and every dispatch ([onTransition], after the rule's ops ran).
 *
 * The host keeps its own ledger of whether embedded focus is granted, from the ops actually performed, so the
 * checks do not trust the table's idea of its state.
 *
 * - **INV-1, leaving releases.** After `shellVisible(0)`, `hostActive(0)`, `hostDetached` or `surfaceLost` the
 *   focus must be back with Home and the state `IDLE`. If the grant is still out the host revokes focus, hides the
 *   keyboard and tells the provider (except after `surfaceLost`: the provider is gone), then reports
 *   [ImeFocusPort.IME_STUCK_GRANT]. Once per grant: a `pin` table that keeps failing is not released twice and
 *   not counted twice, and a table that released on its own is never released again by the host.
 * - **INV-2, no flapping.** A revoke within [FLAP_WINDOW_MS] of the grant is a flap unless the user or the system
 *   ended the session: the field blurred (`remoteImeRequest(0)`), the keyboard went down (`imeInsets(0)`), the
 *   page or Home left (the INV-1 events), or focus came back to Home's own window (`hostWindowFocus(1)`, the user
 *   tapped Home). What is left is a revoke the user did not cause, the shape of #142 (a grant undone by the
 *   handoff's own `hostWindowFocus(0)` 20–35 ms later). [FLAP_LIMIT] flaps within [FLAP_SPAN_MS] report
 *   [ImeFocusPort.IME_FLAP]. Fast taps therefore never count, and the built-in table cannot trip it: it revokes
 *   only on the excused events.
 * - INV-3 (≤ 8 ops a dispatch, re-entrancy ≤ 16) is the kernel's own (`FsmMachine`, `PolicyParser`).
 *
 * Thread-confined with the proxy (the UI thread).
 */
class ImeFocusInvariants(
  private val port: ImeFocusProxy.Port,
  private val fault: (String) -> Unit,
  private val nowNanos: () -> Long = System::nanoTime,
) : FsmObserver {
  companion object {
    const val FLAP_WINDOW_MS = 250L
    const val FLAP_SPAN_MS = 10_000L
    const val FLAP_LIMIT = 2
    private const val MS = 1_000_000L
  }

  /** Embedded focus is out, by the ops performed (the host's ledger). */
  var granted = false
    private set
  private var grantAtNs = 0L
  /** The session was ended by the user or the system since the grant (INV-2 excuse). */
  private var excused = false
  /** A revoke landed inside the flap window; judged when the dispatch that caused it is seen. */
  private var quickRevoke = false
  /** INV-1 already acted for the current grant. */
  private var stuckHandled = false
  private val flaps = LongArray(FLAP_LIMIT)
  private var flapCount = 0

  /** Faults reported so far (diagnostics and tests). */
  var faults = 0
    private set

  /** Every op the proxy performs, before it reaches the port. */
  fun onOp(op: String) {
    when (op) {
      ImeFocusPort.GRANT -> {
        granted = true
        grantAtNs = nowNanos()
        excused = false
        quickRevoke = false
        stuckHandled = false
      }
      ImeFocusPort.REVOKE -> {
        if (granted && !excused && nowNanos() - grantAtNs <= FLAP_WINDOW_MS * MS) quickRevoke = true
        granted = false
      }
    }
  }

  override fun onTransition(event: String, arg: Long, before: String, after: String, ruleIndex: Int, opsMask: Long) {
    val leaving = isLeaving(event, arg)
    val ended = leaving ||
      (event == REMOTE_IME_REQUEST && arg == 0L) ||
      (event == IME_INSETS && arg == 0L) ||
      (event == HOST_WINDOW_FOCUS && arg == 1L)
    if (ended) excused = true
    if (quickRevoke) {
      quickRevoke = false
      if (!excused) flap()
    }
    if (leaving && (granted || after != ImeFocusProxy.State.IDLE.name) && !stuckHandled) {
      stuckHandled = true
      if (granted) {
        granted = false
        port.revokeEmbeddedFocus()
        port.hideIme()
        if (event != SURFACE_LOST) port.reportImeShown(false)
      }
      report(ImeFocusPort.IME_STUCK_GRANT)
    }
  }

  private fun isLeaving(event: String, arg: Long): Boolean = when (event) {
    SHELL_VISIBLE, HOST_ACTIVE -> arg == 0L
    HOST_DETACHED, SURFACE_LOST -> true
    else -> false
  }

  private fun flap() {
    val now = nowNanos()
    var kept = 0
    for (i in 0 until flapCount) if (now - flaps[i] <= FLAP_SPAN_MS * MS) flaps[kept++] = flaps[i]
    flapCount = kept
    if (flapCount == FLAP_LIMIT - 1) {
      flapCount = 0
      report(ImeFocusPort.IME_FLAP)
    } else {
      flaps[flapCount++] = now
    }
  }

  private fun report(code: String) {
    faults++
    fault(code)
  }
}
