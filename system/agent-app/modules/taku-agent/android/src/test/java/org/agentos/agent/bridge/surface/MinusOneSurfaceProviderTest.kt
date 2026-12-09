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
  private val gone = ArrayList<Any>()
  private val provider = MinusOneSurfaceProvider(factory, sdkInt = 36) { gone += it }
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

  /** QA P2 (#126): every way a client ends up without a session reports it once, so the service can drop it. */
  @Test fun clientsWithoutASessionAreReportedGone() {
    val a = FakeClient("a"); val b = FakeClient("b"); val c = FakeClient("c")
    provider.attach(a, null, 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(b, null, 0, viewport, SurfaceBrokerWire.VERSION)
    assertTrue(gone.isEmpty())
    provider.attach(c, null, 0, viewport, SurfaceBrokerWire.VERSION) // evicts a
    assertEquals(listOf<Any>("a"), gone)
    provider.detach("b")
    provider.clientDied("c")
    assertEquals(listOf<Any>("a", "b", "c"), gone)
  }

  @Test fun failedAttachesReportTheClientGone() {
    provider.attach(FakeClient("v"), null, 0, viewport, SurfaceBrokerWire.VERSION + 1)
    provider.attach(FakeClient("p"), null, 0, viewport.copy(widthPx = 0), SurfaceBrokerWire.VERSION)
    factoryResult = { null }
    provider.attach(FakeClient("n"), null, 0, viewport, SurfaceBrokerWire.VERSION)
    factoryResult = { throw IllegalStateException("boom") }
    provider.attach(FakeClient("x"), null, 0, viewport, SurfaceBrokerWire.VERSION)
    factoryResult = { FakeSurface(built.size + 1) }
    provider.attach(FakeClient("d").apply { throwOnSurface = true }, null, 0, viewport, SurfaceBrokerWire.VERSION)
    assertEquals(listOf<Any>("v", "p", "n", "x", "d"), gone)
    assertEquals(0, provider.sessionCount)
  }

  @Test fun brokenSurfaceReportsTheClientGone() {
    provider.attach(FakeClient("home"), null, 0, viewport, SurfaceBrokerWire.VERSION)
    built[0].throwOn = "resize"
    provider.updateViewport("home", viewport.copy(widthPx = 900))
    assertEquals(listOf<Any>("home"), gone)
  }

  @Test fun reattachKeepsTheClient() {
    val home = FakeClient("home")
    provider.attach(home, null, 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(home, null, 0, viewport, SurfaceBrokerWire.VERSION)
    assertTrue("a successful re-attach must not drop the client", gone.isEmpty())
    // A rejected re-attach leaves the old session running, so the client stays too.
    provider.attach(home, null, 0, viewport.copy(heightPx = 0), SurfaceBrokerWire.VERSION)
    assertEquals(1, provider.sessionCount)
    assertTrue(gone.isEmpty())
  }

  @Test fun throwingGoneCallbackDoesNotEscape() {
    val p = MinusOneSurfaceProvider(factory, sdkInt = 36) { throw IllegalStateException("map gone") }
    p.attach(FakeClient("home"), null, 0, viewport, SurfaceBrokerWire.VERSION)
    p.detach("home")
    assertEquals(0, p.sessionCount)
  }

  @Test fun callsForUnknownClientsAreIgnored() {
    provider.updateViewport("ghost", viewport)
    provider.setVisibility("ghost", true, 1f)
    provider.imeState("ghost", false)
    provider.detach("ghost")
    assertEquals(0, provider.sessionCount)
  }
}

/** Shell 1 in the five-shell pool: suspend at a cut while off screen, remount on the next show. */
class MinusOneShellSurfaceTest {
  private class Surface(val n: Int) : EmbeddedSurface {
    val log = ArrayList<String>()
    override val surfacePackage: Any = "pkg-$n"
    override fun resize(widthPx: Int, heightPx: Int) {}
    override fun setImeInset(bottomPx: Int) {}
    override fun setDormant(dormant: Boolean) { log += "dormant=$dormant" }
    override fun clearInputFocus() {}
    override fun release() { log += "release" }
  }

  private class Client(override val key: Any) : MinusOneSurfaceProvider.Client {
    val events = ArrayList<String>()
    override fun onSurface(surfacePackage: Any, sessionId: Long) { events += "surface $surfacePackage #$sessionId" }
    override fun onError(code: Int) { events += "error $code" }
    override fun onImeRequest(show: Boolean) {}
  }

  private val host = Any()
  private val built = ArrayList<Surface>()
  private var hostUp = true
  private val factory = EmbeddedSurfaceFactory { _, _, _, _ -> if (hostUp) Surface(built.size + 1).also { built += it } else null }
  private val registry = org.agentos.agent.bridge.hotbundle.SurfaceLazyInvalidationRegistry()
  private val pool = org.agentos.agent.bridge.shells.FiveShellSurfacePool(registry, { host })
  private lateinit var provider: MinusOneSurfaceProvider
  private val viewport = Viewport(1080, 2400, 420, 0)

  private fun setUp(): Client {
    provider = MinusOneSurfaceProvider(factory, sdkInt = 36, onAnyVisible = MinusOneShellSurface.visibilityRelay { pool })
    pool.register(MinusOneShellSurface({ provider }, { host }), visible = false)
    return Client("home").also { provider.attach(it, "token", 0, viewport, SurfaceBrokerWire.VERSION) }
  }

  @Test fun offscreenAtACutTheSurfaceIsReleasedAndAFreshOneIsSentOnTheNextShow() {
    val home = setUp()
    val shell = org.agentos.agent.bridge.shells.OsShell.MINUS_ONE.surfaceId
    assertTrue(registry.snapshot().single { it.id == shell }.foreground)
    provider.setVisibility("home", visible = false, progress = 0f)
    assertFalse(registry.snapshot().single { it.id == shell }.foreground)
    // The coordinator's cut: off-screen shells are detached through the pool.
    val cut = registry.beginCut()
    pool.detach(shell); registry.markDetached(shell); registry.completeCut(cut)
    assertEquals(listOf("dormant=true", "release"), built[0].log)
    assertEquals(1, provider.sessionCount)
    assertEquals(1, provider.suspendedCount)
    // Swiping back: the provider reports visible, the pool sees it stale and remounts.
    provider.setVisibility("home", visible = true, progress = 1f)
    assertEquals(0, provider.suspendedCount)
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1"), home.events)
    assertFalse(registry.isDirty(shell))
  }

  @Test fun noHostOnRemountReportsTheClientAndCountsAFault() {
    val home = setUp()
    provider.setVisibility("home", visible = false, progress = 0f)
    val shell = org.agentos.agent.bridge.shells.OsShell.MINUS_ONE.surfaceId
    registry.beginCut().also { pool.detach(shell); registry.markDetached(shell); registry.completeCut(it) }
    hostUp = false
    provider.setVisibility("home", visible = true, progress = 1f)
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", home.events.last())
    assertEquals(0, provider.sessionCount)
    assertEquals(org.agentos.agent.bridge.shells.FiveShellSurfacePool.Health.DEGRADED, pool.health(org.agentos.agent.bridge.shells.OsShell.MINUS_ONE))
  }
}
