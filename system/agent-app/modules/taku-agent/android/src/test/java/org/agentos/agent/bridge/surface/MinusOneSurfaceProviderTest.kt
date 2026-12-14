package org.agentos.agent.bridge.surface

import org.junit.Assert.*
import org.junit.Test

class MinusOneSurfaceProviderTest {
  private class FakeSurface(val n: Int, val timeline: MutableList<String>? = null) : EmbeddedSurface {
    val log = ArrayList<String>()
    var waitForDraw = false
    var draw: (() -> Unit)? = null
    var timeout: (() -> Unit)? = null
    var motionFrom: Any? = null
    var sent = 0
    var reusable = false
    override fun restartInWindow() = reusable
    override fun prepareHandoff(previous: EmbeddedSurface) { motionFrom = previous.surfacePackage }
    override fun packageSent() { sent++ }
    override fun whenReady(result: (Boolean) -> Unit) {
      if (waitForDraw) { draw = { result(true) }; timeout = { result(false) } } else result(true)
    }
    var throwOn: String? = null
    var ime: ((Boolean, Boolean) -> Unit)? = null
    override val surfacePackage: Any = "pkg-$n"
    private fun call(s: String) { log += s; timeline?.add("pkg-$n $s"); if (throwOn != null && s.startsWith(throwOn!!)) throw IllegalStateException(s) }
    override fun resize(widthPx: Int, heightPx: Int) = call("resize ${widthPx}x$heightPx")
    override fun setImeInset(bottomPx: Int) = call("ime $bottomPx")
    override fun setDormant(dormant: Boolean) = call("dormant=$dormant")
    override fun clearInputFocus() = call("clearFocus")
    override fun stopForReload() = call("stopForReload")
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
    override fun onImeRequest(show: Boolean, windowFocused: Boolean) { events += if (windowFocused) "ime $show focused" else "ime $show" }
  }

  private val built = ArrayList<FakeSurface>()
  private var factoryResult: () -> FakeSurface? = { FakeSurface(built.size + 1) }
  private val factory = EmbeddedSurfaceFactory { _, _, _, ime -> factoryResult()?.also { it.ime = ime; built += it } }
  private val gone = ArrayList<Any>()
  private val provider = MinusOneSurfaceProvider(factory, sdkInt = 36) { gone += it }
  private val viewport = Viewport(1080, 2400, 420, 0)

  @Test fun missingFeedRootDropsBothWindowsAndAStaleTimeoutCannotKillAReplacement() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    factoryResult = { FakeSurface(built.size + 1).apply { waitForDraw = true } }
    repeat(2) { provider.stopForReload(); provider.remountAfterReload() }
    built[1].timeout!!()
    assertEquals(1, provider.sessionCount)
    built[2].timeout!!()
    assertEquals(0, provider.sessionCount)
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", home.events.last())
    built[2].draw!!()
    assertEquals(2, home.events.size)
    built.forEach { assertEquals(1, it.log.count { entry -> entry == "release" }) }
  }

  @Test fun onlyTheCurrentFeedCanReplaceTheLastShownFrame() {
    val home = FakeClient("home")
    factoryResult = { FakeSurface(built.size + 1).apply { waitForDraw = true } }
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    assertTrue(home.events.isEmpty())
    built[0].draw!!()
    assertEquals(1, home.events.size)
    repeat(2) { provider.stopForReload(); provider.remountAfterReload() }
    built[1].draw!!()
    assertEquals(1, home.events.size)
    assertFalse("release" in built[0].log)
    built[2].draw!!()
    assertEquals(2, home.events.size)
    assertEquals(1, built[0].log.count { it == "release" })
    provider.stopForReload()
    provider.remountAfterReload()
    provider.detach("home")
    built[3].draw!!()
    assertEquals(2, home.events.size)
    built.forEach { assertEquals(1, it.log.count { entry -> entry == "release" }) }
  }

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

  @Test fun keyboardPaddingLeavesTheNavigationBarToTheChat() {
    val home = FakeClient("home")
    val withBar = viewport.copy(navBottomPx = 63)
    provider.attach(home, "token", 0, withBar, SurfaceBrokerWire.VERSION)
    provider.updateViewport("home", withBar.copy(imeBottomPx = 1000))
    provider.updateViewport("home", withBar.copy(imeBottomPx = 40))   // below the bar: no padding
    provider.updateViewport("home", withBar.copy(imeBottomPx = 0))    // still none: nothing sent
    assertEquals(listOf("ime 937", "ime 0"), built[0].log)
  }

  @Test fun aNewNavigationBarHeightGetsAFreshSurfaceUnderTheSameSession() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport.copy(navBottomPx = 63), SurfaceBrokerWire.VERSION)
    provider.setVisibility("home", visible = false, progress = 0f)
    provider.updateViewport("home", viewport.copy(navBottomPx = 126))
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1"), home.events)
    assertEquals(listOf("dormant=true", "release"), built[0].log)
    assertEquals("the fresh surface keeps the dormancy", listOf("dormant=true"), built[1].log)
    assertEquals(1, provider.sessionCount)
    factoryResult = { null }
    provider.updateViewport("home", viewport.copy(navBottomPx = 0))
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", home.events.last())
    assertEquals(0, provider.sessionCount)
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
    built[0].ime!!(true, false)
    built[0].ime!!(false, false)
    assertEquals(listOf("surface pkg-1 #1", "ime true", "ime false"), home.events)
    provider.detach("home")
    built[0].ime!!(true, false) // late focus event after release goes nowhere
    assertEquals(3, home.events.size)
  }

  /** The embedded window's own focus travels with the request, so Home can tell "Home in front" from "Home left". */
  @Test fun embeddedWindowFocusTravelsWithTheRequest() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    built[0].ime!!(true, true)
    assertEquals(listOf("surface pkg-1 #1", "ime true focused"), home.events)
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

  // ---------------------------------------------------------------------- reloads (hot cut, rollback)

  private fun reload() { provider.stopForReload(); provider.remountAfterReload() }

  @Test fun onlyAVisibleDeliveredSessionMayHandOffAndOnlyTheAcceptedReplacementStartsMotion() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    factoryResult = { FakeSurface(built.size + 1).apply { waitForDraw = true } }
    reload()
    assertEquals("pkg-1", built[1].motionFrom)
    assertEquals(0, built[1].sent)
    reload()
    assertNull("unshown replacement is not a source", built[2].motionFrom)
    built[1].draw!!()
    assertEquals(0, built[1].sent)
    built[2].draw!!()
    built[2].draw!!()
    assertEquals(1, built[2].sent)
    reload()
    assertEquals("pkg-3", built[3].motionFrom)
    home.throwOnSurface = true
    built[3].draw!!()
    assertEquals(0, built[3].sent)
    assertEquals(0, provider.sessionCount)
  }

  @Test fun visibilityOrViewportChangesInvalidatePendingGeometry() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    provider.setVisibility("home", false, 0f)
    provider.setVisibility("home", true, 1f)
    provider.remountAfterReload()
    assertNull(built.last().motionFrom)
    provider.stopForReload()
    provider.updateViewport("home", viewport.copy(heightPx = 900))
    provider.remountAfterReload()
    assertNull(built.last().motionFrom)
    provider.setVisibility("home", false, 0f)
    reload()
    assertNull(built.last().motionFrom)
  }

  @Test fun multipleWindowsRetainTheirOwnHostAndDisplayWhenRebuilt() {
    val pairs = mutableListOf<Pair<Int, Any?>>()
    val provider = MinusOneSurfaceProvider(EmbeddedSurfaceFactory { display, token, _, _ ->
      pairs += display to token
      FakeSurface(pairs.size)
    }, 36)
    provider.attach(FakeClient("a"), "window-A", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(FakeClient("b"), "window-B", 3, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    provider.remountAfterReload()
    provider.suspendForCut()
    provider.remountSuspended()
    val expected = listOf(0 to "window-A", 3 to "window-B")
    assertEquals(expected + expected + expected, pairs)
  }

  @Test fun noStaleImeCallbackCanTakeFocusFromTheReplacement() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    built[0].ime!!(true, false)
    provider.remountAfterReload()
    built[0].ime!!(true, false)
    built[1].ime!!(true, true)
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1", "ime true focused"), home.events)
  }

  @Test fun consecutiveReloadsRemountAFreshSurfaceEachTimeAndReleaseTheOldOne() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    repeat(3) { reload() }
    // One new surface per reload, all sent under the same session id; Home swaps the package.
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1", "surface pkg-3 #1", "surface pkg-4 #1"), home.events)
    // Every replaced surface was stopped before its reload and released after it, exactly once.
    for (old in built.dropLast(1)) assertEquals(listOf("stopForReload", "release"), old.log)
    assertEquals(emptyList<String>(), built.last().log)
    assertEquals(1, provider.sessionCount)
    assertEquals(1L, provider.sessionId("home"))
    assertEquals(0, provider.stoppedForReloadCount)
  }

  @Test fun theOldSurfaceKeepsItsFrameUntilTheClientHasTheNewPackage() {
    val timeline = ArrayList<String>()
    val home = object : MinusOneSurfaceProvider.Client {
      override val key: Any = "home"
      override fun onSurface(surfacePackage: Any, sessionId: Long) { timeline += "client got $surfacePackage" }
      override fun onError(code: Int) { timeline += "error $code" }
      override fun onImeRequest(show: Boolean, windowFocused: Boolean) {}
    }
    factoryResult = { FakeSurface(built.size + 1, timeline) }
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    assertEquals(1, provider.stoppedForReloadCount)
    // Stopped, not released: the window keeps the last frame while the reload runs.
    assertEquals(listOf("client got pkg-1", "pkg-1 stopForReload"), timeline)
    provider.remountAfterReload()
    assertEquals(listOf("client got pkg-1", "pkg-1 stopForReload", "client got pkg-2", "pkg-1 release"), timeline)
  }

  @Test fun aDormantSessionIsRebuiltDormant() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.setVisibility("home", visible = false, progress = 0f)
    reload()
    assertEquals(listOf("dormant=true"), built[1].log)
    assertEquals(true, provider.isDormant("home"))
  }

  @Test fun stoppingTwiceBeforeTheRemountStopsOnce() {
    // A rollback or APK-fallback reload can start before the previous one's remount ran.
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    provider.stopForReload()
    provider.remountAfterReload()
    provider.remountAfterReload()
    assertEquals(listOf("stopForReload", "release"), built[0].log)
    assertEquals(2, built.size)
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1"), home.events)
  }

  @Test fun aSessionTheHotCutSuspendedIsLeftForItsWake() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.suspendForCut()
    reload()
    assertEquals(1, built.size)
    assertEquals(1, provider.suspendedCount)
    provider.remountSuspended()
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1"), home.events)
  }

  @Test fun aSuspendAfterTheStopWinsAndTheRemountSkipsIt() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    provider.suspendForCut()
    provider.remountAfterReload()
    assertEquals(listOf("stopForReload", "release"), built[0].log)
    assertEquals(1, built.size)
    assertEquals(0, provider.stoppedForReloadCount)
    assertEquals(1, provider.suspendedCount)
  }

  @Test fun aFailedRebuildDropsTheSessionAndTellsTheClient() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    factoryResult = { throw IllegalStateException("no runtime") }
    provider.remountAfterReload()
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", home.events.last())
    assertEquals(listOf("stopForReload", "release"), built[0].log)
    assertEquals(0, provider.sessionCount)
    assertEquals(listOf<Any>("home"), gone)
  }

  @Test fun aClientThatDetachedDuringTheReloadGetsNothing() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    provider.detach("home")
    provider.remountAfterReload()
    assertEquals(1, built.size)
    assertEquals(listOf("stopForReload", "release"), built[0].log)
  }

  @Test fun aClientThatDiesOnTheNewPackageLeavesNoSurfaceBehind() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.stopForReload()
    home.throwOnSurface = true
    provider.remountAfterReload()
    assertEquals(listOf("stopForReload", "release"), built[0].log)
    assertEquals(listOf("release"), built[1].log)
    assertEquals(0, provider.sessionCount)
  }

  @Test fun aSurfaceThatThrowsOnStopIsDroppedAndTheClientReconnects() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    built[0].throwOn = "stopForReload"
    provider.stopForReload()
    provider.remountAfterReload()
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", home.events.last())
    assertEquals(1, built.size)
    assertEquals(0, provider.sessionCount)
  }

  @Test fun registeredProvidersFollowTheHostsReloads() {
    val home = FakeClient("home")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    MinusOneReloads.register(provider)
    MinusOneReloads.register(provider)
    try {
      assertEquals(1, MinusOneReloads.size)
      MinusOneReloads.beforeReload()
      MinusOneReloads.afterReload()
      assertEquals(listOf("surface pkg-1 #1", "surface pkg-2 #1"), home.events)
    } finally {
      MinusOneReloads.unregister(provider)
    }
    MinusOneReloads.beforeReload()
    assertEquals(0, provider.stoppedForReloadCount)
  }

  @Test fun everySessionIsRebuiltOnItsOwnReload() {
    val home = FakeClient("home")
    val second = FakeClient("second")
    provider.attach(home, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    provider.attach(second, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    repeat(2) { reload() }
    assertEquals(listOf("surface pkg-1 #1", "surface pkg-3 #1", "surface pkg-5 #1"), home.events)
    assertEquals(listOf("surface pkg-2 #2", "surface pkg-4 #2", "surface pkg-6 #2"), second.events)
    assertEquals(6, built.size)
    assertEquals(4, built.count { it.log.lastOrNull() == "release" })
  }

  @Test fun retainedWindowReplacesOnlyTheReactTreeAndIgnoresThePreviousReadyTimeout() {
    val client = FakeClient("home")
    provider.attach(client, "token", 0, viewport, SurfaceBrokerWire.VERSION)
    val first = built.single()
    first.reusable = true
    first.waitForDraw = true
    provider.stopForReload()
    provider.remountAfterReload()
    val obsolete = first.timeout!!
    provider.stopForReload()
    provider.remountAfterReload()
    obsolete()
    first.draw!!()
    assertEquals(1, provider.sessionCount)
    assertEquals(listOf("surface pkg-1 #1"), client.events)
    assertEquals(1, built.size)
    assertEquals(2, first.sent)
    provider.stopForReload()
    provider.remountAfterReload()
    first.timeout!!()
    assertEquals(0, provider.sessionCount)
    assertEquals(1, first.log.count { it == "release" })
    assertEquals("error ${SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED}", client.events.last())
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
    override fun stopForReload() { log += "stopForReload" }
    override fun release() { log += "release" }
  }

  private class Client(override val key: Any) : MinusOneSurfaceProvider.Client {
    val events = ArrayList<String>()
    override fun onSurface(surfacePackage: Any, sessionId: Long) { events += "surface $surfacePackage #$sessionId" }
    override fun onError(code: Int) { events += "error $code" }
    override fun onImeRequest(show: Boolean, windowFocused: Boolean) {}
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
