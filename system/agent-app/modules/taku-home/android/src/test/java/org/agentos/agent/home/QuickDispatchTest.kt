package org.agentos.agent.home

import org.agentos.agent.home.assistant.InvocationScreenshot
import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.SystemAssistantEntry.Route
import org.agentos.agent.home.ui.assistant.QuickDispatch
import org.agentos.agent.home.ui.assistant.ScreenLiveCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickDispatchTest {
  private class Recorder(private val refuse: Map<String, String> = emptyMap()) {
    val calls = mutableListOf<Pair<String, JSONObject>>()
    val live = ScreenLiveCall { method, params ->
      calls += method to params
      refuse[method]?.let { throw ScreenLiveCall.Refused(it, null) }
      if (method == "assistant/live-start") JSONObject().put("liveTalk", JSONObject().put("sessionId", "live-1"))
      else JSONObject()
    }
  }

  @Test fun powerLongPressOpensQuickDispatchTextWithoutAnyCall() {
    val route = SystemAssistantEntry.routeFor(null)
    assertEquals(Route.Hardware, route)
    assertTrue(route.quickDispatch)
    // Text entry, never the voice/Live path: nothing talks to Live until the call button.
    assertEquals("text", route.mode)
    assertTrue(SystemAssistantEntry.autoScreenshot(null, SystemAssistantEntry.POWER_BUTTON_LONG_PRESS))
    val recorder = Recorder()
    assertTrue(recorder.calls.isEmpty())
    // Navigation-handle gestures keep their own entries.
    assertFalse(Route.NavHold.quickDispatch)
    assertFalse(Route.NavDoubleTap.quickDispatch)
  }

  @Test fun screenshotAttachesByDefaultAndTheCrossRemovesIt() {
    val shot = InvocationScreenshot<String>()
    shot.begin("inv-1")
    assertNull("nothing shows before the gateway kept the capture", shot.attached.value)
    assertTrue(shot.offer("inv-1", "png"))
    assertEquals(InvocationScreenshot.Attached("inv-1", "png"), shot.attached.value)
    assertEquals("inv-1", shot.latest)
    assertTrue(QuickDispatch.showsScreenshot(quickDispatch = true, attached = true, capturing = false))

    shot.detach()
    assertNull(shot.attached.value)
    assertNull("the next submit names no invocation, so it carries no screenshot", shot.latest)
  }

  @Test fun aLateCaptureOfAnOlderInvocationNeverAttaches() {
    val shot = InvocationScreenshot<String>()
    shot.begin("inv-1")
    shot.begin("inv-2")
    assertFalse(shot.offer("inv-1", "old"))
    assertNull(shot.attached.value)
    shot.offer("inv-2", "new")
    shot.forget("inv-1")
    assertEquals("new", shot.attached.value?.image)
    shot.forget("inv-2")
    assertNull(shot.attached.value)
  }

  @Test fun chipAndCallButtonBelongToQuickDispatchOnly() {
    assertFalse(QuickDispatch.showsScreenshot(quickDispatch = false, attached = true, capturing = false))
    assertFalse(QuickDispatch.showsScreenshot(quickDispatch = true, attached = true, capturing = true))
    assertFalse(QuickDispatch.showsScreenshot(quickDispatch = true, attached = false, capturing = false))
    assertTrue(QuickDispatch.offersCall(quickDispatch = true, dictating = false))
    assertFalse(QuickDispatch.offersCall(quickDispatch = true, dictating = true))
    assertFalse(QuickDispatch.offersCall(quickDispatch = false, dictating = false))
  }

  @Test fun dispatchCollapsesTheOverlayOnceHandedOver() {
    assertFalse(QuickDispatch.closesAfterDispatch(dispatched = true, sending = true))
    assertTrue(QuickDispatch.closesAfterDispatch(dispatched = true, sending = false))
    assertFalse(QuickDispatch.closesAfterDispatch(dispatched = false, sending = false))
  }

  @Test fun callButtonStartsLiveLookingAtTheScreen() {
    val recorder = Recorder()
    assertEquals(ScreenLiveCall.Outcome.Started("live-1"), recorder.live.start("thread-9"))
    assertEquals(listOf("assistant/live-start", "assistant/live-set-vision"), recorder.calls.map { it.first })
    assertEquals("thread-9", recorder.calls[0].second.getString("threadId"))
    val vision = recorder.calls[1].second
    assertEquals("screen", vision.getString("mode"))
    assertEquals("live-1", vision.getString("sessionId"))
  }

  @Test fun aCallThatCannotSeeTheScreenIsStoppedAgain() {
    val recorder = Recorder(refuse = mapOf("assistant/live-set-vision" to "UNKNOWN_METHOD"))
    assertEquals(ScreenLiveCall.Outcome.Failed("UNKNOWN_METHOD"), recorder.live.start(null))
    assertEquals(listOf("assistant/live-start", "assistant/live-set-vision", "assistant/live-stop"), recorder.calls.map { it.first })
    assertFalse(recorder.calls[0].second.has("threadId"))
    assertEquals("live-1", recorder.calls[2].second.getString("sessionId"))
  }

  @Test fun aRefusedStartReportsItsCodeAndGoesNoFurther() {
    val recorder = Recorder(refuse = mapOf("assistant/live-start" to "HOST_REQUIRED"))
    assertEquals(ScreenLiveCall.Outcome.Failed("HOST_REQUIRED"), recorder.live.start(""))
    assertEquals(listOf("assistant/live-start"), recorder.calls.map { it.first })
  }
}
