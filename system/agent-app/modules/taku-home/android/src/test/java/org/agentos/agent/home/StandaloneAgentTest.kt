package org.agentos.agent.home

import android.content.Intent
import java.io.File
import org.agentos.agent.bridge.StandaloneAgent
import org.agentos.agent.home.ui.EntrySwipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No -1 page: Home is the desktop only, and Taku (the conversation Activity) is one global standalone entry. The launch
 * policy is pure; the Compose and Activity wiring needs a device, so it is pinned as source text.
 */
class StandaloneAgentTest {
  private fun src(path: String) = File("src/main/java/org/agentos/agent/home/$path").readText()
  private val screen = src("ui/HomeScreen.kt")
  private val activity = src("HomeActivity.kt")
  private val controller = src("ui/HomeController.kt")
  private val entry = src("ui/AssistantEntry.kt")

  @Test fun itLaunchesLikeALauncherIconSoARunningConversationComesBackAsItWasLeft() {
    val launch = StandaloneAgent.LAUNCH
    assertEquals(Intent.ACTION_MAIN, launch.action)
    assertEquals(Intent.CATEGORY_LAUNCHER, launch.category)
    assertEquals("org.agentos.agent.MainActivity", launch.className)
    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED, launch.flags)
    // Never a fresh copy: no flag that clears or duplicates the conversation's task.
    for (flag in listOf(Intent.FLAG_ACTIVITY_CLEAR_TASK, Intent.FLAG_ACTIVITY_CLEAR_TOP, Intent.FLAG_ACTIVITY_MULTIPLE_TASK, Intent.FLAG_ACTIVITY_NO_HISTORY))
      assertEquals(0, launch.flags and flag)
    // The island and notifications keep their own thread-specific launch of the same Activity.
    assertTrue(src("assistant/AssistantSession.kt").contains("private const val CHAT_ACTIVITY = \"${StandaloneAgent.ACTIVITY}\""))
  }

  @Test fun theHomePagerHasNoMinusOnePage() {
    for (gone in listOf("PAGE_MINUS_ONE", "MinusOne", "minusOne", "AskTakuPage", "home.minusone"))
      assertFalse(gone, screen.contains(gone))
    assertTrue(screen.contains("const val PAGE_HOME = 0"))
    assertFalse(activity.contains("PAGE_MINUS_ONE"))
    assertTrue(activity.contains("rememberPagerState(initialPage = PAGE_HOME)"))
    assertFalse(controller.contains("minus-one"))
    assertFalse(File("src/main/java/org/agentos/agent/home/minusone").exists())
    assertFalse(File("src/main/java/org/agentos/agent/home/ui/AskTakuPage.kt").exists())
    assertFalse(File("../surface-broker.contract.json").exists())
  }

  @Test fun theAiEntryOpensTheStandaloneAgentOnATapOrASwipeUpAndKeepsTypingAndTalking() {
    assertTrue(controller.contains("if (!StandaloneAgent.open(context, source)) notice("))
    // A single tap (no second tap within the double-tap timeout) opens Taku; a double tap still types.
    assertTrue(entry.contains("if (second == null) controller.openStandaloneAgent()"))
    assertTrue(entry.contains("controller.openTextInput()"))
    assertTrue(entry.contains("controller.startVoiceHold()"))
    // A pull up from the arc opens Taku; system edge starts never reach the entry.
    assertTrue(entry.contains("if (EntrySwipe.opensAgent(moved.x, moved.y)) { change.consume(); swipedUp = true } else cancelled = true"))
    assertTrue(entry.contains("if (swipedUp) {\n            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)\n            controller.openStandaloneAgent()"))
    assertTrue(entry.contains("if (gestures.systemStart) return@awaitEachGesture"))
    assertTrue(entry.contains("onClick(\"Open Taku\") { controller.openStandaloneAgent(); true }"))
  }

  @Test fun onlyAMostlyVerticalPullUpOpensTheAgent() {
    assertTrue(EntrySwipe.opensAgent(0f, -30f))
    assertTrue(EntrySwipe.opensAgent(10f, -30f))
    assertFalse("sideways belongs to the pager", EntrySwipe.opensAgent(40f, -30f))
    assertFalse("down", EntrySwipe.opensAgent(0f, 30f))
    assertFalse(EntrySwipe.opensAgent(-30f, -30f))
  }

  @Test fun fusionsRequestAndTheLiveDesktopOpenTheSameAgent() {
    assertTrue(activity.contains("request is org.agentos.agent.home.fusion.core.FusionSeams.HomeRequest.OpenAgent"))
    assertTrue(activity.contains("StandaloneAgent.open(this, org.agentos.agent.bridge.StandaloneAgent.SOURCE_FUSION)"))
    val bridge = src("livehome/LiveHomeBridgeModule.kt")
    assertTrue(bridge.contains("Function(\"openAgent\") {\n      if (StandaloneAgent.open(context, StandaloneAgent.SOURCE_LIVE_DESKTOP)) ok() else error(\"LAUNCH_FAILED\")"))
    // The power / side key and the system assistant keep Home's own composer and voice (unchanged).
    assertTrue(activity.contains("intent.action == Intent.ACTION_ASSIST || voice"))
  }
}
