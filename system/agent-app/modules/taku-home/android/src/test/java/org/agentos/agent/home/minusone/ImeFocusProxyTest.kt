package org.agentos.agent.home.minusone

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

  @Test fun windowLosingFocusClosesTheKeyboard() {
    shown()
    proxy.onHostWindowFocus(false)
    assertEquals(State.IDLE, proxy.state)
    assertEquals(listOf("revoke", "hide", "report=false"), log)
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

  @Test fun releaseWhileIdleDoesNothing() {
    proxy.onShellVisible(true)
    proxy.onRemoteImeRequest(false)
    proxy.onHostWindowFocus(false)
    proxy.onShellVisible(false)
    proxy.onSurfaceLost()
    proxy.onImeInsets(false)
    assertTrue(log.isEmpty())
  }
}
