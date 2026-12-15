package org.agentos.agent.home

import org.agentos.agent.home.assistant.LiveTalkSetup
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveTalkSetupTest {
  private fun settings(profile: String, falConfigured: Boolean, geminiConfigured: Boolean = false) = JSONObject()
    .put("fal", JSONObject().put("configured", falConfigured))
    .put("live", JSONObject().put("profileId", profile).put("gemini", JSONObject().put("configured", geminiConfigured)))

  @Test fun aMissingFalKeyForGrokOpensTheFalCard() {
    assertEquals("fal", LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, settings("fal-grok", false)))
  }

  @Test fun aMissingGeminiKeyOpensGeminiSetupGuidance() {
    assertEquals("gemini", LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, settings("gemini-live", false, geminiConfigured = false)))
    assertEquals("gemini", LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", "gemini-live", null))
    assertEquals("gemini", LiveTalkSetup.service("PROVIDER_REMOVED", "gemini-live", settings("gemini-live", true, geminiConfigured = true)))
    assertNull(LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, settings("gemini-live", false, geminiConfigured = true)))
  }

  @Test fun anAcceptedGrokConnectionLosingItsKeyOpensTheFalCard() {
    assertEquals("fal", LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", "fal-grok", null))
    assertEquals("fal", LiveTalkSetup.service("PROVIDER_REMOVED", "fal-grok", null))
  }

  @Test fun withoutTheProviderOnlyTakuAudiosOwnAnswerCounts() {
    // A configured key means the missing key is someone else's; unknown settings prove nothing.
    assertNull(LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, settings("fal-grok", true)))
    assertNull(LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, null))
    assertNull(LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, JSONObject().put("live", JSONObject().put("profileId", "fal-grok"))))
    assertNull(LiveTalkSetup.service("PROVIDER_NOT_CONFIGURED", null, JSONObject().put("live", JSONObject().put("profileId", "gemini-live"))))
  }

  @Test fun otherFailuresNeedNoSetupPage() {
    for (code in listOf("NETWORK_FAILED", "PERMISSION_DENIED", "CONNECT_TIMEOUT", "NETWORK_TLS_FAILED", "PROVIDER_QUOTA_EXCEEDED"))
      assertNull(code, LiveTalkSetup.service(code, "fal-grok", settings("fal-grok", false)))
    assertEquals(false, LiveTalkSetup.missingKey("NETWORK_FAILED"))
    assertEquals(true, LiveTalkSetup.missingKey("PROVIDER_NOT_CONFIGURED"))
  }

  @Test fun aRefusedKeyOpensTheAcceptedProvidersKeyPage() {
    assertEquals(LiveTalkSetup.GEMINI, LiveTalkSetup.service("PROVIDER_AUTH_FAILED", "gemini-live", null))
    assertEquals(LiveTalkSetup.FAL, LiveTalkSetup.service("PROVIDER_AUTH_FAILED", "fal-grok", null))
    // Before a provider is known the refusal cannot be attributed, and it never triggers a settings read.
    assertNull(LiveTalkSetup.service("PROVIDER_AUTH_FAILED", null, settings("gemini-live", false)))
    assertEquals(false, LiveTalkSetup.missingKey("PROVIDER_AUTH_FAILED"))
  }
}
