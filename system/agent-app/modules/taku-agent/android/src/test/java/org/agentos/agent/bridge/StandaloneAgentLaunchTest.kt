package org.agentos.agent.bridge

import android.content.Intent
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Taku, the standalone Agent, is the one global way to the conversation now that Home has no -1 page. Home (taku-home)
 * and Live Lab share [StandaloneAgent]; the -1 page's surface broker is gone from this module.
 */
class StandaloneAgentLaunchTest {
  @Test fun oneLauncherIconStyleLaunchThatBringsTheRunningConversationBack() {
    val launch = StandaloneAgent.LAUNCH
    assertEquals(Intent.ACTION_MAIN, launch.action)
    assertEquals(Intent.CATEGORY_LAUNCHER, launch.category)
    assertEquals(HandoffDecision.CONVERSATION, launch.className)
    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED, launch.flags)
    for (flag in listOf(Intent.FLAG_ACTIVITY_CLEAR_TASK, Intent.FLAG_ACTIVITY_CLEAR_TOP, Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
      assertEquals(0, launch.flags and flag)
  }

  @Test fun liveLabOpensTheAgentAndNoLongerShowsTheMinusOneSwitch() {
    val lab = File("src/main/java/org/agentos/agent/bridge/livelab/LiveLabActivity.kt").readText()
    assertTrue(lab.contains("\"打开 Taku Agent\" to ::openAgent"))
    assertTrue(lab.contains("StandaloneAgent.open(this, StandaloneAgent.SOURCE_LIVE_LAB)"))
    assertFalse(lab.contains("minus_one_surface"))
  }

  @Test fun theMinusOneSurfaceBrokerIsGone() {
    assertFalse(File("src/main/java/org/agentos/agent/bridge/surface").exists())
    val manifest = File("src/main/AndroidManifest.xml").readText()
    assertFalse(manifest.contains("TakuSurfaceBrokerService"))
    assertFalse(manifest.contains("-1 page"))
  }
}
