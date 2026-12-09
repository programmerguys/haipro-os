package org.agentos.agent.home.minusone

import java.io.File
import org.agentos.agent.home.minusone.ImeFocusProxy.State
import org.junit.Assert.*
import org.junit.Test

class ImeFocusProxyTest {
  private val log = ArrayList<String>()
  private val proxy = ImeFocusProxy(object : ImeFocusProxy.Port {
    override fun grantEmbeddedFocus() { log += "grant" }
    override fun revokeEmbeddedFocus() { log += "revoke" }
    override fun hideIme() { log += "hide" }
    override fun reportImeShown(shown: Boolean) { log += "report=$shown" }
  })

  private fun shown() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onImeInsets(true)
    log.clear()
  }

  @Test fun requestGrantsFocusAndInsetsConfirmTheKeyboard() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.REQUESTED, proxy.state)
    assertEquals(listOf("grant"), log)
    proxy.onImeInsets(true)
    assertEquals(State.SHOWN, proxy.state)
    assertEquals(listOf("grant", "report=true"), log)
  }

  @Test fun repeatedRequestsAreIdempotent() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onRemoteImeRequest(true)
    proxy.onImeInsets(true)
    proxy.onImeInsets(true)
    proxy.onRemoteImeRequest(true)
    assertEquals(listOf("grant", "report=true"), log)
  }

  @Test fun requestWhileOffScreenIsRefused() {
    proxy.onRemoteImeRequest(true)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("report=false"), log)
  }

  @Test fun requestWithoutWindowFocusIsRefused() {
    proxy.onShellVisible(true)
    proxy.onHostWindowFocus(false)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("report=false"), log)
    proxy.onHostWindowFocus(true)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.REQUESTED, proxy.state)
  }

  @Test fun remoteReleaseHidesAndRevokes() {
    shown()
    proxy.onRemoteImeRequest(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
  }

  /**
   * Device regression (#142 on Pixel 9): granting focus moves window focus to the embedded window,
   * so Home's window reports focus loss ~20–35 ms later. That is the handoff, not Home leaving:
   * the grant must stand and the keyboard must not be hidden.
   */
  @Test fun handoffFocusLossKeepsTheKeyboard() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onHostWindowFocus(false) // before the insets arrive
    proxy.onImeInsets(true)
    assertEquals(State.SHOWN, proxy.state)
    assertEquals(listOf("grant", "report=true"), log)
  }

  @Test fun handoffFocusLossAfterTheInsetsKeepsTheKeyboard() {
    shown()
    proxy.onHostWindowFocus(false)
    assertEquals(State.SHOWN, proxy.state)
    assertTrue(log.toString(), log.isEmpty())
  }

  @Test fun tappingTheFieldTwiceAfterTheHandoffStaysShown() {
    shown()
    proxy.onHostWindowFocus(false)
    proxy.onRemoteImeRequest(true)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.SHOWN, proxy.state)
    assertTrue(log.toString(), log.isEmpty())
  }

  @Test fun pausingHomeAfterTheHandoffClosesTheKeyboardAndResumeAllowsItAgain() {
    shown()
    proxy.onHostWindowFocus(false)
    proxy.onHostActive(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
    log.clear()
    proxy.onRemoteImeRequest(true) // refused while paused
    assertEquals(listOf("report=false"), log)
    log.clear()
    proxy.onHostActive(true)
    proxy.onHostWindowFocus(true)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.REQUESTED, proxy.state)
    assertEquals(listOf("grant"), log)
  }

  @Test fun swipingAwayAfterTheHandoffClosesTheKeyboardAndPagingBackReopensIt() {
    shown()
    proxy.onHostWindowFocus(false)
    proxy.onShellVisible(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
    log.clear()
    proxy.onHostWindowFocus(true) // revoke handed focus back to Home's window
    assertTrue(log.toString(), log.isEmpty())
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onHostWindowFocus(false)
    proxy.onImeInsets(true)
    assertEquals(State.SHOWN, proxy.state)
    assertEquals(listOf("grant", "report=true"), log)
  }

  @Test fun detachAfterTheHandoffClosesTheKeyboard() {
    shown()
    proxy.onHostWindowFocus(false)
    proxy.onHostDetached()
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
  }

  @Test fun focusReturningToHomeAfterTheHandoffClosesTheKeyboard() {
    shown()
    proxy.onHostWindowFocus(false)
    proxy.onHostWindowFocus(true) // the embedded window lost focus back to Home
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
  }

  @Test fun embeddedFieldBlurringAfterTheHandoffClosesTheKeyboard() {
    shown()
    proxy.onHostWindowFocus(false)
    proxy.onRemoteImeRequest(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
  }

  @Test fun windowFocusLostWhileIdleRefusesTheNextRequest() {
    proxy.onShellVisible(true)
    proxy.onHostWindowFocus(false) // shade / recents with no field focused
    proxy.onRemoteImeRequest(true)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("report=false"), log)
  }

  /** The shell must report Home's resume/pause; window focus alone cannot see Home leave. */
  @Test fun homeScreenFeedsActivityLifecycleToTheShell() {
    val source = File("src/main/java/org/agentos/agent/home/ui/HomeScreen.kt").readText()
    assertTrue(source.contains("Lifecycle.Event.ON_PAUSE -> host.onHostActive(false)"))
    assertTrue(source.contains("Lifecycle.Event.ON_RESUME -> host.onHostActive(true)"))
  }

  @Test fun swipingThePageAwayClosesTheKeyboard() {
    shown()
    proxy.onShellVisible(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
  }

  @Test fun pendingRequestIsCancelledWhenThePageLeaves() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    log.clear()
    proxy.onShellVisible(false)
    proxy.onImeInsets(true) // a late inset must not resurrect it
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
  }

  @Test fun userDismissingTheKeyboardHandsFocusBack() {
    shown()
    proxy.onImeInsets(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "report=false"), log)
  }

  @Test fun insetsFlickerBeforeTheKeyboardOpensIsIgnored() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(true)
    proxy.onImeInsets(false)
    assertEquals(State.REQUESTED, proxy.state)
  }

  @Test fun surfaceLossClearsFocusWithoutTalkingToTheDeadProvider() {
    shown()
    proxy.onSurfaceLost()
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide"), log)
  }

  /** QA P1 (#126): page dropped by the pager (detach) and paged back (re-attach) with Home focused. */
  @Test fun reattachWithWindowFocusAllowsTheKeyboardAgain() {
    shown()
    proxy.onHostDetached()
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
    log.clear()
    proxy.onHostAttached(windowHasFocus = true)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.REQUESTED, proxy.state)
    assertEquals(listOf("grant"), log)
    proxy.onImeInsets(true)
    assertEquals(State.SHOWN, proxy.state)
  }

  @Test fun reattachWithoutWindowFocusStillRefuses() {
    proxy.onShellVisible(true)
    proxy.onHostDetached()
    proxy.onHostAttached(windowHasFocus = false)
    proxy.onRemoteImeRequest(true)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("report=false"), log)
  }

  /** The shell must feed the real window focus back on attach, not only register the listener. */
  @Test fun shellReReadsWindowFocusOnAttach() {
    val source = File("src/main/java/org/agentos/agent/home/minusone/MinusOneSurfaceShell.kt").readText()
    val attached = source.substringAfter("override fun onViewAttachedToWindow(v: View) {").substringBefore("override fun onViewDetachedFromWindow")
    assertTrue(attached, attached.contains("ime.onHostAttached(v.hasWindowFocus())"))
    val detached = source.substringAfter("override fun onViewDetachedFromWindow(v: View) {").substringBefore("})")
    assertTrue(detached, detached.contains("ime.onHostDetached()"))
  }

  @Test fun releaseWhileIdleDoesNothing() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(false)
    proxy.onHostWindowFocus(false)
    proxy.onShellVisible(false)
    proxy.onHostActive(false)
    proxy.onHostDetached()
    proxy.onSurfaceLost()
    proxy.onImeInsets(false)
    assertTrue(log.isEmpty())
  }
}
