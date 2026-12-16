package org.agentos.agent.home

import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.longPressEndsTakuLive
import org.agentos.agent.home.ui.assistant.TakuLiveEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveEntryTest {
  @Test fun onlyOpenHardwareTextEntryOffersTakuLive() {
    val hardware = SystemAssistantEntry.routeFor(null)
    assertTrue(TakuLiveEntry.visible(open = true, quickDispatch = hardware.quickDispatch, dictating = false))
    for (trigger in listOf("nav_handle_long_press", "nav_handle_double_tap")) {
      val route = SystemAssistantEntry.routeFor(trigger)
      assertFalse(TakuLiveEntry.visible(open = true, quickDispatch = route.quickDispatch, dictating = false))
    }
    assertFalse(TakuLiveEntry.visible(open = true, quickDispatch = false, dictating = false))
    assertFalse(TakuLiveEntry.visible(open = false, quickDispatch = true, dictating = false))
    assertFalse(TakuLiveEntry.visible(open = true, quickDispatch = true, dictating = true))
  }

  @Test fun aSecondLongPressEndsTheActiveSession() {
    // The power key, with or without an invocation type, and `cmd voiceinteraction show`.
    for (trigger in listOf(null, "", "unknown_trigger")) {
      val route = SystemAssistantEntry.routeFor(trigger)
      assertTrue(longPressEndsTakuLive(route, suggestion = false, active = true))
      assertFalse("opens the overlay as usual", longPressEndsTakuLive(route, suggestion = false, active = false))
    }
  }

  @Test fun navigationGesturesAndAgentCapturesLeaveTheSessionRunning() {
    for (trigger in listOf("nav_handle_long_press", "nav_handle_double_tap"))
      assertFalse(longPressEndsTakuLive(SystemAssistantEntry.routeFor(trigger), suggestion = false, active = true))
    assertFalse(longPressEndsTakuLive(SystemAssistantEntry.routeFor(null), suggestion = true, active = true))
  }

  @Test fun onlySuccessfulLaunchClosesTheEntry() {
    val calls = mutableListOf<String>()
    val error = TakuLiveEntry.openPanel({ calls += "open"; null }, { calls += "close" })
    assertNull(error)
    assertEquals(listOf("open", "close"), calls)
  }

  @Test fun aRefusalKeepsTheComposerOpenAndHasALocalizedMessage() {
    val messages = mapOf(
      "DEVICE_LOCKED" to R.string.assistant_taku_live_locked,
      "VOICE_BUSY" to R.string.assistant_taku_live_busy,
      "UNAVAILABLE" to R.string.assistant_taku_live_unavailable,
      "OTHER" to R.string.assistant_taku_live_unavailable,
    )
    for ((code, message) in messages) {
      val result = TakuLiveEntry.openPanel({ code }, { error("unexpected close") })
      assertEquals(message, result)
    }
  }
}
