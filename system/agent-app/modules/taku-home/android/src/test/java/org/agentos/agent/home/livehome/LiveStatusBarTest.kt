package org.agentos.agent.home.livehome

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStatusBarTest {
  @Test fun onlyTheTwoStylesAreKnown() {
    assertEquals(true, LiveStatusBar.lightIcons("light"))
    assertEquals(false, LiveStatusBar.lightIcons("dark"))
    for (bad in listOf(null, "", "Light", "auto", "black")) assertNull(bad, LiveStatusBar.lightIcons(bad))
  }

  @Test fun theBridgeExposesItAndAFallbackRestoresTheNativeIcons() {
    val bridge = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeBridgeModule.kt").readText()
    assertTrue(bridge.contains("Function(\"setStatusBarStyle\")"))
    val runtime = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeRuntime.kt").readText()
    assertTrue(runtime.contains("LiveStatusBar.reset()"))
    val activity = File("src/main/java/org/agentos/agent/home/HomeActivity.kt").readText()
    assertTrue("Home attaches its window on resume", activity.contains("LiveStatusBar.attach(this)"))
    // The camera-cutout island is SystemUI's (system/island); Home starts no React Native island of its own.
    assertTrue("Home starts no RN island", !activity.contains("LiveIslandLauncher"))
  }

  @Test fun resetForgetsTheLiveDesktopsStyle() {
    assertTrue(LiveStatusBar.request("light"))
    assertEquals("light", LiveStatusBar.style)
    LiveStatusBar.reset()
    assertNull(LiveStatusBar.style)
    LiveStatusBar.reset()
    assertNull("idempotent", LiveStatusBar.style)
  }

  @Test fun theGoldenCloserResetsTheIconsEvenWithNoDesktopListening() {
    assertTrue(LiveStatusBar.request("light"))
    LiveHomeRuntime.closeFromGolden("golden:test")
    assertNull(LiveStatusBar.style)
  }

  @Test fun everyHostPathBackToTheNativeDesktopResetsTheIcons() {
    val host = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeHost.kt").readText()
    val fallBack = host.substring(host.indexOf("private fun fallBack()"), host.indexOf("private fun stopSurface()"))
    assertTrue("fallBack (watchdog, native failure, JS and golden signals) resets", fallBack.contains("LiveStatusBar.reset()"))
    assertTrue("a null host (switch off, breaker tripped) resets",
      host.contains("createLive(activity, topInset, bottomInset).also { if (it == null) { LiveStatusBar.reset(); LiveChrome.reset() } }"))
    val runtime = File("src/main/java/org/agentos/agent/home/livehome/LiveHomeRuntime.kt").readText()
    assertTrue(runtime.contains("private val goldenCloser: (String) -> Unit = { reason -> closeFromGolden(reason) }"))
  }
}
