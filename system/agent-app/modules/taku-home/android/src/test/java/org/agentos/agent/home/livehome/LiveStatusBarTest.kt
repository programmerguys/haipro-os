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
    assertTrue("Home keeps the resident island up", activity.contains("LiveIslandLauncher.ensure(this, \"home\")"))
  }
}
