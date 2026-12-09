package org.agentos.agent.home.minusone

import com.haipro.live.policy.FsmMachine
import com.haipro.live.policy.FsmPort
import com.haipro.live.policy.PolicySlot
import org.agentos.agent.bridge.liveos.policy.LivePolicy

/**
 * Soft-keyboard focus for the embedded -1 surface.
 *
 * A `SurfaceControlViewHost` window has no focus of its own: the system gives it input focus only
 * when the host asks (`SurfaceView.requestFocus` hands focus to the embedded window), and the
 * keyboard follows window focus. So the provider reports "a text field wants the keyboard", the
 * host decides whether that is allowed right now, and the host takes focus back whenever the
 * page leaves the screen or Home stops being the foreground screen, which closes the keyboard.
 *
 * Granting focus moves window focus off Home's own window: the system focuses the embedded window
 * instead, so Home's window reports `onWindowFocusChanged(false)` 20–35 ms after the grant. That
 * loss is the handoff we asked for, not Home leaving the screen, and must not take focus back
 * (doing so closed the keyboard right after it opened on device). While the embedded window holds
 * focus, Home's window focus says nothing about Home; real departures still close the keyboard
 * through the page leaving ([onShellVisible]), the host view detaching ([onHostDetached]), the
 * activity pausing ([onHostActive]), the keyboard insets going away ([onImeInsets]) or the
 * provider's field blurring ([onRemoteImeRequest]). Focus coming back to Home's own window while
 * handed off means the embedded window lost it, so that closes the keyboard too.
 *
 * The embedded text field shows the keyboard itself once its window holds focus; the host never
 * forces the IME open, it only grants and revokes focus.
 *
 * Since Live-OS A2 the decisions above are a policy table, not code: each method dispatches one event of the
 * `home.minusone.ime-focus` port into a [FsmMachine], and the table's rules choose the [Port] calls. The built-in
 * table (`spec/live-policy/tables/home.minusone.ime-focus.json`, compiled in as [ImeFocusPort.BUILTIN]) is a
 * rule-for-rule transcription of the Kotlin this class had at #143, and is what runs unless a table is renamed
 * into `<files>/live_policy/` ([LivePolicy]); a new table takes effect at the next event, in the same process.
 * Whatever the table says, [ImeFocusInvariants] guarantees that leaving the page releases focus (INV-1) and
 * reports a table that flaps the keyboard (INV-2), so the host can roll it back.
 */
class ImeFocusProxy internal constructor(
  private val port: Port,
  slot: PolicySlot,
  faults: (String) -> Unit,
  nowNanos: () -> Long,
) {
  /**
   * [slot] defaults to this process's live slot for the port ([LivePolicy]); without an installed host (JVM unit
   * tests) that is a private fixed slot holding the built-in table.
   */
  constructor(
    port: Port,
    slot: PolicySlot = LivePolicy.slot(ImeFocusPort.SPEC, ImeFocusPort.BUILTIN),
  ) : this(port, slot, { code -> LivePolicy.reportFault(slot, code) }, System::nanoTime)

  interface Port {
    /** Give input focus to the embedded window (SurfaceView.requestFocus). */
    fun grantEmbeddedFocus()
    /** Take input focus back to Home (SurfaceView.clearFocus). */
    fun revokeEmbeddedFocus()
    /** Hide the keyboard on Home's window. */
    fun hideIme()
    /** Tell the provider whether the keyboard is up, so its text field can blur when it closes. */
    fun reportImeShown(shown: Boolean)
  }

  enum class State {
    /** No embedded text field holds focus. */
    IDLE,
    /** Focus granted; waiting for the keyboard insets to appear. */
    REQUESTED,
    /** Keyboard is up over the embedded field. */
    SHOWN,
  }

  internal val invariants = ImeFocusInvariants(port, faults, nowNanos)

  private val machine = FsmMachine(slot, FsmPort { op, arg ->
    invariants.onOp(op)
    when (op) {
      ImeFocusPort.GRANT -> port.grantEmbeddedFocus()
      ImeFocusPort.REVOKE -> port.revokeEmbeddedFocus()
      ImeFocusPort.HIDE -> port.hideIme()
      ImeFocusPort.REPORT -> port.reportImeShown(arg != 0L)
    }
  }, invariants, LivePolicy.trace(slot))

  /** The table's state (abi 1 fixes the state names to this enum's). */
  val state: State
    get() = when (machine.state()) {
      "REQUESTED" -> State.REQUESTED
      "SHOWN" -> State.SHOWN
      else -> State.IDLE
    }

  /** Sequence number of the table this proxy last ran (0 for the built-in or an unstamped table). */
  internal val tableSeq: Long get() = machine.tableSeq()

  /** Digest of the table this proxy last ran. */
  internal val tableDigest: String get() = machine.table().digest

  /** The provider's text field gained (true) or lost (false) focus. */
  fun onRemoteImeRequest(show: Boolean) = dispatch(ImeFocusPort.E_REMOTE_IME_REQUEST, show)

  /** IME insets on Home's window: the only proof that the keyboard is really up or down. */
  fun onImeInsets(visible: Boolean) = dispatch(ImeFocusPort.E_IME_INSETS, visible)

  /**
   * Home's window gained or lost focus. With no grant outstanding this is the notification shade,
   * recents or another app. With a grant outstanding, losing focus is the handoff to the embedded
   * window (see the class comment) and is kept; regaining it after the handoff means the embedded
   * window lost focus back to Home, which ends the keyboard session.
   */
  fun onHostWindowFocus(focused: Boolean) = dispatch(ImeFocusPort.E_HOST_WINDOW_FOCUS, focused)

  /**
   * The host SurfaceView joined a window again (paging back after the pager dropped the page).
   * Detaching recorded "no window focus"; without re-reading the real focus here, the window focus
   * would stay false while Home is focused and every later keyboard request would be refused.
   */
  fun onHostAttached(windowHasFocus: Boolean) = dispatch(ImeFocusPort.E_HOST_ATTACHED, windowHasFocus)

  /** The host SurfaceView left its window: the page is gone, close the keyboard. */
  fun onHostDetached() = dispatch(ImeFocusPort.E_HOST_DETACHED, false)

  /** Home's activity resumed (true) or paused (false: app switch, recents, screen off, lock). */
  fun onHostActive(active: Boolean) = dispatch(ImeFocusPort.E_HOST_ACTIVE, active)

  /** The -1 page is on-screen (progress > 0 and visible) or not. */
  fun onShellVisible(visible: Boolean) = dispatch(ImeFocusPort.E_SHELL_VISIBLE, visible)

  /** The embedded surface went away (broker died, session evicted). */
  fun onSurfaceLost() = dispatch(ImeFocusPort.E_SURFACE_LOST, false)

  private fun dispatch(event: Int, arg: Boolean) = machine.dispatch(event, if (arg) 1L else 0L)
}
