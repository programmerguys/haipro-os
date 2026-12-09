package org.agentos.agent.home.minusone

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
 */
class ImeFocusProxy(private val port: Port) {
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

  var state = State.IDLE
    private set

  private var windowFocused = true
  private var shellVisible = false
  private var hostActive = true
  /** Home's window gave up focus to the embedded window after a grant (the expected handoff). */
  private var handedOff = false

  /** The provider's text field gained (true) or lost (false) focus. */
  fun onRemoteImeRequest(show: Boolean) {
    if (!show) { release(reportHidden = true); return }
    if (state != State.IDLE) return
    if (!windowFocused || !shellVisible || !hostActive) { port.reportImeShown(false); return }
    port.grantEmbeddedFocus()
    state = State.REQUESTED
  }

  /** IME insets on Home's window: the only proof that the keyboard is really up or down. */
  fun onImeInsets(visible: Boolean) {
    when {
      visible && state == State.REQUESTED -> { state = State.SHOWN; port.reportImeShown(true) }
      !visible && state == State.SHOWN -> {
        // Dismissed by Back or the IME's own button: hand focus back and let the field blur.
        port.revokeEmbeddedFocus()
        state = State.IDLE
        handedOff = false
        port.reportImeShown(false)
      }
    }
  }

  /**
   * Home's window gained or lost focus. With no grant outstanding this is the notification shade,
   * recents or another app. With a grant outstanding, losing focus is the handoff to the embedded
   * window (see the class comment) and is kept; regaining it after the handoff means the embedded
   * window lost focus back to Home, which ends the keyboard session.
   */
  fun onHostWindowFocus(focused: Boolean) {
    if (state != State.IDLE) {
      if (!focused) { handedOff = true; return }
      if (handedOff) { release(reportHidden = true); return }
      return
    }
    windowFocused = focused
  }

  /**
   * The host SurfaceView joined a window again (paging back after the pager dropped the page).
   * Detaching recorded "no window focus"; without re-reading the real focus here, [windowFocused]
   * would stay false while Home is focused and every later keyboard request would be refused.
   */
  fun onHostAttached(windowHasFocus: Boolean) { windowFocused = windowHasFocus }

  /** The host SurfaceView left its window: the page is gone, close the keyboard. */
  fun onHostDetached() {
    release(reportHidden = true)
    windowFocused = false
  }

  /** Home's activity resumed (true) or paused (false: app switch, recents, screen off, lock). */
  fun onHostActive(active: Boolean) {
    hostActive = active
    if (!active) release(reportHidden = true)
  }

  /** The -1 page is on-screen (progress > 0 and visible) or not. */
  fun onShellVisible(visible: Boolean) {
    shellVisible = visible
    if (!visible) release(reportHidden = true)
  }

  /** The embedded surface went away (broker died, session evicted). */
  fun onSurfaceLost() = release(reportHidden = false)

  private fun release(reportHidden: Boolean) {
    if (state == State.IDLE) return
    port.revokeEmbeddedFocus()
    port.hideIme()
    state = State.IDLE
    handedOff = false
    if (reportHidden) port.reportImeShown(false)
  }
}
