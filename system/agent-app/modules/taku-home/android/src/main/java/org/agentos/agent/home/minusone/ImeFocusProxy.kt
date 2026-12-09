package org.agentos.agent.home.minusone

/**
 * Soft-keyboard focus for the embedded -1 surface.
 *
 * A `SurfaceControlViewHost` window has no focus of its own: the system gives it input focus only
 * when the host asks (`SurfaceView.requestFocus` hands focus to the embedded window), and the
 * keyboard follows window focus. So the provider reports "a text field wants the keyboard", the
 * host decides whether that is allowed right now, and the host takes focus back whenever the
 * page leaves the screen or Home loses window focus, which closes the keyboard with it.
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

  /** The provider's text field gained (true) or lost (false) focus. */
  fun onRemoteImeRequest(show: Boolean) {
    if (!show) { release(reportHidden = true); return }
    if (state != State.IDLE) return
    if (!windowFocused || !shellVisible) { port.reportImeShown(false); return }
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
        port.reportImeShown(false)
      }
    }
  }

  /** Home's window gained or lost focus (notification shade, recents, another app). */
  fun onHostWindowFocus(focused: Boolean) {
    windowFocused = focused
    if (!focused) release(reportHidden = true)
  }

  /**
   * The host SurfaceView joined a window again (paging back after the pager dropped the page).
   * Detaching recorded "no window focus"; without re-reading the real focus here, [windowFocused]
   * would stay false while Home is focused and every later keyboard request would be refused.
   */
  fun onHostAttached(windowHasFocus: Boolean) = onHostWindowFocus(windowHasFocus)

  /** The host SurfaceView left its window: treat it as focus loss. */
  fun onHostDetached() = onHostWindowFocus(false)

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
    if (reportHidden) port.reportImeShown(false)
  }
}
