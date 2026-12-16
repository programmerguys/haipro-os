package org.agentos.agent.home

import org.agentos.agent.home.assistant.HomeAssistantAccess
import org.agentos.agent.home.assistant.allowsHomeAssistantCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveAccessTest {
  private val methods = listOf(
    "assistant/taku-live-open",
    "assistant/taku-live-get",
    "assistant/taku-live-set-mic",
    "assistant/taku-live-stop",
  )

  @Test fun statusAndEveryControlRequireRootEvenWithoutContent() {
    val inputs = listOf(
      null,
      JSONObject(),
      JSONObject().put("content", false).put("mode", "text"),
      JSONObject().put("sessionId", "test-session").put("muted", true),
      JSONObject().put("sessionId", "test-session").put("muted", false),
    )
    for (method in methods) {
      for (args in inputs) {
        assertEquals(method, "taku.root", HomeAssistantAccess.requiredScope(method, args))
      }
    }
  }

  @Test fun theSystemGestureExceptionDoesNotAuthorizeTakuLive() {
    for (method in methods) {
      assertFalse(method, allowsHomeAssistantCall(method, systemGesture = { true }, permitted = { false }))
      assertTrue(method, allowsHomeAssistantCall(method, systemGesture = { false }, permitted = { true }))
    }
  }

  @Test fun controlOnlyHomeStateDoesNotExposeTheRealtimeSession() {
    assertEquals("taku.control", HomeAssistantAccess.requiredScope("assistant/get", JSONObject()))
    val snapshot = JSONObject().put("active", true).put("sessionId", "test-session")
      .put("phase", "LISTENING").put("panelVisible", true).put("micMuted", false)
    val full = JSONObject(snapshot.toString()).put("takuLive", snapshot).put("entry", "text")
      .put("voice", JSONObject().put("listening", false).put("takuLive", snapshot).put("sessionId", "test-session"))
      .put("turn", JSONObject().put("active", false).put("takuLive", snapshot))

    val visible = HomeAssistantAccess.uiState(full)
    assertTrue(visible.getBoolean("contentRedacted"))
    assertEquals("text", visible.getString("entry"))
    for (field in listOf("takuLive", "active", "sessionId", "phase", "panelVisible", "micMuted")) {
      assertFalse(field, visible.has(field))
    }
    for (field in listOf("voice", "turn")) {
      val nested = visible.getJSONObject(field)
      assertFalse(nested.has("takuLive"))
      assertFalse(nested.has("sessionId"))
    }
  }
}
