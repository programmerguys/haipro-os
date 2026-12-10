package org.agentos.agent.home.assistant

import org.junit.Assert.*
import org.junit.Test

class HomeComposerScreenshotPolicyTest {
  private val draft = HomeComposer.Draft("thread", "revision", "poll", emptyList(), null)
  @Test fun ordinaryChatKeepsConfiguredScreenshotPolicy() {
    val request = HomeComposer.Request.new(draft, null)
    assertFalse(request.submission().has("includeInvocationScreenshot"))
    assertNull(HomeComposer.Request.parse(request.submission().put("text", draft.text)).pollSendIntentId)
  }
  @Test fun backgroundPollOptOutSurvivesSavedRequestAndRetry() {
    val request = HomeComposer.Request.new(draft, null, pollSendIntentId = "poll-intent")
    assertEquals(false, request.submission().get("includeInvocationScreenshot"))
    val restored = HomeComposer.Request.parse(request.submission().put("text", draft.text))
    assertEquals("poll-intent", restored.pollSendIntentId)
    assertEquals(request.id, restored.id)
    assertEquals(false, restored.submission().get("includeInvocationScreenshot"))
  }
  @Test fun theOverlaysCrossKeepsTheInvocationAndLeavesTheScreenshotOut() {
    val invocation = "00000000-0000-4000-8000-000000000032"
    val plain = HomeComposer.Request.new(draft, null, invocationId = invocation)
    assertEquals(invocation, plain.submission().getString("invocationId"))
    assertFalse("an ordinary overlay message claims its screenshot", plain.submission().has("includeInvocationScreenshot"))
    val detached = HomeComposer.Request.new(draft, null, invocationId = invocation, screenshotDetached = true)
    // Still names the invocation: the gateway adds the app the user was in, never `Taku Agent`.
    assertEquals(invocation, detached.submission().getString("invocationId"))
    assertEquals(false, detached.submission().get("includeInvocationScreenshot"))
    val restored = HomeComposer.Request.parse(detached.submission().put("text", draft.text))
    assertTrue("a saved request replays with the same choice", restored.screenshotDetached)
    assertEquals(detached.submission().toString(), restored.submission().toString())
    assertFalse("no invocation, nothing to detach", HomeComposer.Request.new(draft, null, screenshotDetached = true)
      .submission().has("includeInvocationScreenshot"))
  }
}
