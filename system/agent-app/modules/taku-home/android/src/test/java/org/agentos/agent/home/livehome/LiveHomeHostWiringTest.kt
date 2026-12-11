package org.agentos.agent.home.livehome

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Source pins for the dual-mode host (Compose and React need a device, so the wiring is read as text,
 * like MinusOneSurfaceReattachTest does for the -1 layer).
 */
class LiveHomeHostWiringTest {
  private val homeScreen = File("src/main/java/org/agentos/agent/home/ui/HomeScreen.kt").readText()
  private val host = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeHost.kt").readText()
  private val pagerBody = homeScreen.substring(homeScreen.indexOf("HorizontalPager("), homeScreen.indexOf("// The desktop's navigation state"))

  @Test fun theMainDesktopPageIsLiveOnlyWithAHostAndKeepsTheNativePageAsItsFallback() {
    val live = Regex("""page == PAGE_HOME && liveHome != null -> LiveHomePage\(liveHome\) \{\s*HomePage\(controller, 0,""")
    assertTrue("live branch wraps the native home page", live.containsMatchIn(pagerBody))
    // The plain native branch is still there, right after, for a null host (switch off or tripped).
    assertTrue(pagerBody.indexOf("page == PAGE_HOME && liveHome != null") < pagerBody.indexOf("page == PAGE_HOME -> HomePage("))
  }

  @Test fun theHostAndItsSignalsLiveAtScreenLevelNotInsideThePager() {
    assertFalse(pagerBody.contains("LiveHomeHost.create"))
    assertFalse(pagerBody.contains("LiveHomeLifecycle"))
    assertTrue(homeScreen.contains("LiveHomeLifecycle(liveHome)"))
    assertTrue(homeScreen.contains("LiveHomeHost.create(it, topInset, bottomInset)"))
  }

  @Test fun theMinusOneSurfaceLayerStaysOutsideThePager() {
    // PR #168: the -1 SurfaceView must never ride inside a pager page.
    val layer = homeScreen.indexOf("if (minusOne != null) MinusOneSurfaceLayer(minusOne, pager, PAGE_FEED)")
    assertTrue(layer > 0)
    assertTrue(layer < homeScreen.indexOf("HorizontalPager("))
    assertFalse(pagerBody.contains("MinusOneSurfaceLayer"))
  }

  @Test fun offByDefaultTheHostIsNeverCreated() {
    assertTrue(host.contains("if (!switch.optedIn) return null"))
    assertTrue(host.contains("if (decision.mode != LiveHomeSwitch.Mode.LIVE) return null"))
  }

  @Test fun theNativePageCoversTheReactViewUntilItsFirstFrame() {
    val page = host.substring(host.indexOf("fun LiveHomePage("))
    assertTrue(page.contains("if (!host.live) { native(); return }"))
    assertTrue(page.contains("alpha = if (ready) 1f else 0f"))
    // Native on top (composed after the AndroidView) while not ready, so it also keeps the touches.
    assertTrue(page.indexOf("AndroidView(") < page.indexOf("if (!ready) native()"))
  }

  @Test fun everyNativeFailureFallsBackAndTheReactComponentNameMatchesJs() {
    assertTrue(host.contains("const val COMPONENT = \"LiveHomeRoot\""))
    val index = File("../../../index.ts").readText()
    assertTrue(index.contains("AppRegistry.registerComponent('LiveHomeRoot'"))
    for (reason in listOf("no-react-host", "no-surface-view", "surface-start")) assertTrue(reason, host.contains("fail(\"$reason\")"))
    assertTrue(host.contains("switch.timedOut()"))
  }

  @Test fun theBridgeModuleIsRegistered() {
    val config = File("../expo-module.config.json").readText()
    assertTrue(config.contains("org.agentos.agent.home.livehome.LiveHomeBridgeModule"))
    val module = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeBridgeModule.kt").readText()
    assertTrue(module.contains("Name(\"TakuHomeBridge\")"))
    for (fn in listOf("listApps", "launchApp", "openAppInfo", "requestUninstall", "getLayout", "saveLayout")) assertTrue(fn, module.contains("AsyncFunction(\"$fn\")"))
    for (fn in listOf("requestNativeFallback", "reportReady")) assertTrue(fn, module.contains("Function(\"$fn\")"))
  }
}
