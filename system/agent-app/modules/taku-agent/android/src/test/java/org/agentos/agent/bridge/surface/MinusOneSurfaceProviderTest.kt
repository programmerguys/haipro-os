package org.agentos.agent.bridge.surface

import org.junit.Assert.*
import org.junit.Test

class MinusOneSurfaceProviderTest {
  private class FakeSurface(val n: Int) : EmbeddedSurface {
    val log = ArrayList<String>()
    var throwOn: String? = null
    var ime: ((Boolean) -> Unit)? = null
    override val surfacePackage: Any = "pkg-$n"
    private fun call(s: String) { log += s; if (throwOn != null && s.startsWith(throwOn!!)) throw IllegalStateException(s) }
    override fun resize(widthPx: Int, heightPx: Int) = call("resize ${widthPx}x$heightPx")
    override fun setImeInset(bottomPx: Int) = call("ime $bottomPx")
    override fun setDormant(dormant: Boolean) = call("dormant=$dormant")
    override fun clearInputFocus() = call("clearFocus")
    override fun release() = call("release")
  }

  private class FakeClient(override val key: Any) : MinusOneSurfaceProvider.Client {
    val events = ArrayList<String>()
    var throwOnSurface = false
    override fun onSurface(surfacePackage: Any, sessionId: Long) {
      events += "surface $surfacePackage #$sessionId"
      if (throwOnSurface) throw IllegalStateException("client died")
    }
    override fun onError(code: Int) { events += "error $code" }
    override fun onImeRequest(show: Boolean) { events += "ime $show" }
  }

  private val built = ArrayList<FakeSurface>()
  private var factoryResult: () -> FakeSurface? = { FakeSurface(built.size + 1) }
  private val factory = EmbeddedSurfaceFactory { _, _, _, ime -> factoryResult()?.also { it.ime = ime; built += it } }
  private val provider = MinusOneSurfaceProvider(factory, sdkInt = 36)
  private val viewport = Viewport(1080, 2400, 420, 0)

  @Test fun attachServesOneSurfacePerClient() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    assertEquals(listOf("surface pkg-1 #1"), home.events)
    assertEquals(1, provider.sessionCount)
    assertEquals(false, provider.isDormant("home"))
  }

  @Test fun reattachReplacesInsteadOfStacking() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    assertEquals(1, provider.sessionCount)
    assertEquals(listOf("release"), built[0].log)
    assertEquals(2L, provider.sessionId("home"))
  }

  @Test fun rejectsWrongVersionOldSdkAndBadViewport() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION + 1)
    MinusOneSurfaceProvider(factory, sdkInt = 34).attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(home, "token", 0, viewport.copy(widthPx = 0), SurfaceBrokerWire.VERSION)
    assertEquals(listOf(
      "error ${SurfaceBrokerWire.ERR_VERSION_MISMATCH}",
      "error ${SurfaceBrokerWire.ERR_UNSUPPORTED_SDK}",
      "error ${SurfaceBrokerWire.ERR_BAD_VIEWPORT}",
    ), home.events)
    assertTrue(built.isEmpty())
  }

  @Test fun missingReactHostAndFactoryCrashBecomeErrors() {
    val home = FakeClient("home")
    factoryResult = { null }
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    factoryResult = { throw IllegalStateException("createSurface blew up") }
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    assertEquals(listOf("error ${SurfaceBrokerWire.ERR_NO_REACT_HOST}", "error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}"), home.events)
    assertEquals(0, provider.sessionCount)
  }

  @Test fun viewportSyncResizesOnlyOnSizeChange() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.updateViewport("home", viewport)
    provider.updateViewport("home", viewport.copy(imeBottomPx = 800))
    provider.updateViewport("home", viewport.copy(imeBottomPx = 800, heightPx = 2000))
    provider.updateViewport("home", viewport.copy(heightPx = -1))
    provider.updateViewport("stranger", viewport.copy(widthPx = 5))
    assertEquals(listOf("ime 800", "resize 1080x2000"), built[0].log)
  }

  @Test fun offScreenSessionsGoDormantAndWakeOnce() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.setVisibility("home", visible = false, progress = 0f)
    provider.setVisibility("home", visible = false, progress = 0f)
    assertEquals(true, provider.isDormant("home"))
    provider.setVisibility("home", visible = true, progress = 0f)   // still progress 0: dormant
    provider.setVisibility("home", visible = true, progress = Float.NaN)
    provider.setVisibility("home", visible = true, progress = 0.3f)
    provider.setVisibility("home", visible = true, progress = 1f)
    assertEquals(false, provider.isDormant("home"))
    assertEquals(listOf("dormant=true", "dormant=false"), built[0].log)
  }

  @Test fun imeClosingOnHomeBlursTheField() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.imeState("home", true)
    provider.imeState("home", false)
    assertEquals(listOf("clearFocus"), built[0].log)
  }

  @Test fun embeddedFieldFocusIsForwardedToTheClient() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    built[0].ime!!(true)
    built[0].ime!!(false)
    assertEquals(listOf("surface pkg-1 #1", "ime true", "ime false"), home.events)
    provider.detach("home")
    built[0].ime!!(true) // late focus event after release goes nowhere
    assertEquals(3, home.events.size)
  }

  @Test fun clientDeathReleasesItsSurface() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.clientDied("home")
    assertEquals(0, provider.sessionCount)
    assertEquals(listOf("release"), built[0].log)
    provider.clientDied("home") // a second notice is harmless
    assertEquals(listOf("release"), built[0].log)
  }

  @Test fun clientThatDiesBeforeTheReplyLeavesNoSurfaceBehind() {
    val home = FakeClient("home").apply { throwOnSurface = true }
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    assertEquals(0, provider.sessionCount)
    assertEquals(listOf("release"), built[0].log)
  }

  @Test fun brokenSurfaceIsReleasedAndClientToldToReconnect() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    built[0].throwOn = "dormant"
    provider.setVisibility("home", false, 0f)
    assertEquals(0, provider.sessionCount)
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", home.events.last())
    assertEquals("release", built[0].log.last())
  }

  @Test fun releaseThatThrowsDoesNotEscape() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    built[0].throwOn = "release"
    provider.detach("home")
    assertEquals(0, provider.sessionCount)
  }

  @Test fun sessionCapEvictsTheOldestClient() {
    val a = FakeClient("a"); val b = FakeClient("b"); val c = FakeClient("c")
    provider.attach(a, null, 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(b, null, 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(c, null, 0, viewport, SurfaceBrokerWire.VERSION)
    assertEquals(2, provider.sessionCount)
    assertNull(provider.sessionId("a"))
    assertEquals("error ${SurfaceBrokerWire.ERR_EVICTED}", a.events.last())
    assertEquals(listOf("release"), built[0].log)
  }

  @Test fun releaseAllFreesEverything() {
    provider.attach(FakeClient("a"), null, 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(FakeClient("b"), null, 0, viewport, SurfaceBrokerWire.VERSION)
    built[1].throwOn = "release"
    provider.releaseAll()
    assertEquals(0, provider.sessionCount)
    assertEquals(listOf("release"), built[0].log)
  }

  @Test fun callsForUnknownClientsAreIgnored() {
    provider.updateViewport("ghost", viewport)
    provider.setVisibility("ghost", true, 1f)
    provider.imeState("ghost", false)
    provider.detach("ghost")
    assertEquals(0, provider.sessionCount)
  }
}
