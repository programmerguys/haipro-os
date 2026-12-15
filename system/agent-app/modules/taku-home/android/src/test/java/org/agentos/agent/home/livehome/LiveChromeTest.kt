package org.agentos.agent.home.livehome

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Home's stock bottom edge over the live desktop (LiveChrome / TakuHomeBridge.setChromeHidden). */
class LiveChromeTest {
  @Test fun offByDefaultAndARequestPublishesOnlyChanges() {
    val seen = mutableListOf<Boolean>()
    val state = LiveChromeState { seen += it }
    assertFalse(state.hidden)
    state.request(true); state.request(true); state.request(false)
    assertEquals(listOf(true, false), seen)
  }

  @Test fun aCutKeepsTheEdgeHiddenForATreeThatAsksAgain() {
    val state = LiveChromeState()
    state.request(true)
    state.markStale()
    assertTrue("no flash of the arc mid-cut", state.hidden)
    state.request(true)
    state.settle()
    assertTrue(state.hidden)
    assertFalse(state.stale)
  }

  @Test fun aCutBringsTheEdgeBackForATreeThatStoppedAsking() {
    val state = LiveChromeState()
    state.request(true)
    state.markStale()
    state.settle()
    assertFalse("liveui/undo to factory, rollback, a rewrite without the call", state.hidden)
    // Nothing hidden: a cut marks nothing, settle changes nothing.
    state.markStale(); assertFalse(state.stale)
    state.settle(); assertFalse(state.hidden)
  }

  @Test fun resetAlwaysWins() {
    val state = LiveChromeState()
    state.request(true)
    state.reset()
    assertFalse(state.hidden)
    state.request(true); state.markStale(); state.reset()
    assertFalse(state.hidden); assertFalse(state.stale)
  }

  @Test fun hiddenOnlyOnTheLiveDesktopPageAndFadedBackAsThePagerLeavesIt() {
    val home = 1
    assertEquals(0f, LiveChrome.hiddenProgress(false, home, 0f, home), 0f)
    assertEquals(1f, LiveChrome.hiddenProgress(true, home, 0f, home), 0f)
    assertEquals(0.75f, LiveChrome.hiddenProgress(true, home, 0.25f, home), 1e-6f)
    assertEquals("three quarters back from the next page", 0.75f, LiveChrome.hiddenProgress(true, home + 1, -0.75f, home), 1e-6f)
    assertEquals(0f, LiveChrome.hiddenProgress(true, home + 1, 0f, home), 0f)
    assertEquals("the -1 page", 0f, LiveChrome.hiddenProgress(true, 0, 0f, home), 0f)
    assertTrue(LiveChrome.interactive(0f))
    assertTrue(LiveChrome.interactive(0.49f))
    assertFalse("the live desktop owns the bottom edge", LiveChrome.interactive(0.5f))
    assertFalse(LiveChrome.interactive(1f))
  }

  @Test fun theGoldenCloserAndJsFallbackShowTheEdgeAgain() {
    LiveChrome.request(true)
    assertTrue(LiveChrome.bottomHidden)
    LiveHomeRuntime.closeFromGolden("golden:test")
    assertFalse(LiveChrome.bottomHidden)
  }

  @Test fun everyWayBackToTheNativeDesktopResetsTheEdgeBesideTheStatusBar() {
    val host = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeHost.kt").readText()
    val fallBack = host.substring(host.indexOf("private fun fallBack()"), host.indexOf("private fun stopSurface()"))
    assertTrue(fallBack.contains("LiveChrome.reset()"))
    assertTrue(host.contains("if (it == null) { LiveStatusBar.reset(); LiveChrome.reset() }"))
    val runtime = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeRuntime.kt").readText()
    assertEquals("closeFromGolden and fallback", 2, Regex("""LiveStatusBar\.reset\(\)\n {4}LiveChrome\.reset\(\)""").findAll(runtime).count())
    // A new host (new React tree) and every reload mark the request stale; the first frame settles it.
    assertTrue(host.contains("init {\n    // A new React tree is coming for this host"))
    assertTrue(host.contains("LiveCutCover(CoverOps(), onUncovered = LiveChrome::settle)"))
    val ready = host.substring(host.indexOf("LiveHomeRuntime.Signal.Ready ->"), host.indexOf("is LiveHomeRuntime.Signal.Fallback"))
    assertTrue(ready.contains("LiveChrome.settle()"))
  }

  @Test fun theBridgeAndHomeScreenWiring() {
    val bridge = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeBridgeModule.kt").readText()
    assertTrue(bridge.contains("Function(\"setChromeHidden\") { hidden: Boolean ->\n      LiveChrome.request(hidden)"))
    val screen = File("src/main/java/org/agentos/agent/home/ui/HomeScreen.kt").readText()
    assertTrue(screen.contains("LiveChrome.hiddenProgress(liveHome.live && LiveChrome.bottomHidden, pager.currentPage, pager.currentPageOffsetFraction, PAGE_HOME)"))
    assertTrue(screen.contains("visibility = { MinusOneMotion.entryAlpha(entryProgress()) * (1f - chromeProgress()) }, interactive = entryInteractive && chromeInteractive"))
    // The strip owns the arc, its hint and the page dots, all drawn with its visibility.
    val entry = File("src/main/java/org/agentos/agent/home/ui/AssistantEntry.kt").readText()
    assertTrue(entry.contains(".graphicsLayer { alpha = visibility() },"))
    assertTrue(entry.contains("PageDots(pageCount, page, Modifier.align(Alignment.BottomCenter).padding(bottom = navInset + TakuSpacing.sm).graphicsLayer { alpha = visibility() })"))
  }
}
