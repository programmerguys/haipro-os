package org.agentos.agent.home

import org.agentos.agent.home.onboarding.AiAccess
import org.agentos.agent.home.onboarding.Connection
import org.agentos.agent.home.onboarding.OnboardingAction
import org.agentos.agent.home.onboarding.OnboardingDecision
import org.agentos.agent.home.onboarding.OnboardingException
import org.agentos.agent.home.onboarding.OnboardingFacts
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.onboarding.OnboardingStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OnboardingRulesTest {
  @Test fun dismissUnlocksHomeRegardlessOfAiAndSurvivesReplayOrRestart() {
    val saved = OnboardingRules.dismiss(OnboardingStep.CONNECT_AI)
    assertEquals(OnboardingStep.DISMISSED, saved)
    assertEquals(saved, OnboardingStep.parse(saved.id))
    for (ai in AiAccess.entries) for (replay in listOf(false, true)) {
      val f = facts(stored = saved, ai = ai).copy(testMode = replay)
      assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_DISMISSED), OnboardingRules.decide(f))
      assertFalse(OnboardingRules.shouldComplete(f))
      assertFalse(OnboardingRules.takesOverHome(saved))
    }
    assertEquals(saved, OnboardingRules.dismiss(saved))
    assertEquals(OnboardingStep.COMPLETED, OnboardingRules.dismiss(OnboardingStep.COMPLETED))
  }

  @Test fun dismissDoesNotSkipTheNameOrClaimAiWasConnected() {
    for (step in listOf(null, OnboardingStep.INTRO, OnboardingStep.NAME, OnboardingStep.ALL_SET)) {
      try { OnboardingRules.dismiss(step); fail("dismiss at $step") }
      catch (e: OnboardingException) { assertEquals("WRONG_STEP", e.code) }
    }
    assertFalse(OnboardingRules.canFinish(facts(stored = OnboardingStep.CONNECT_AI)))
  }

  private fun facts(stored: OnboardingStep? = null, ready: Boolean = true, ai: AiAccess = AiAccess.UNAVAILABLE, nameSet: Boolean? = false) =
    OnboardingFacts(stored, ready, ai, nameSet)

  @Test fun aFreshUserSeesTheIntro() {
    // No stored value: first boot, or after a factory reset cleared Settings.Secure.
    assertEquals(OnboardingDecision.Show(OnboardingStep.INTRO), OnboardingRules.decide(facts()))
  }

  @Test fun anUnknownStoredValueStartsOver() {
    assertNull(OnboardingStep.parse("garbage"))
    assertEquals(OnboardingDecision.Show(OnboardingStep.INTRO), OnboardingRules.decide(facts(stored = OnboardingStep.parse("garbage"))))
  }

  @Test fun itResumesFromTheSavedStep() {
    assertEquals(OnboardingDecision.Show(OnboardingStep.NAME), OnboardingRules.decide(facts(stored = OnboardingStep.NAME)))
    assertEquals(OnboardingDecision.Show(OnboardingStep.CONNECT_AI), OnboardingRules.decide(facts(stored = OnboardingStep.CONNECT_AI)))
  }

  @Test fun completedNeverShowsAgainEvenWhenAiIsUnavailable() {
    for (ai in AiAccess.entries)
      assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_COMPLETED), OnboardingRules.decide(facts(stored = OnboardingStep.COMPLETED, ai = ai)))
    assertFalse(OnboardingRules.shouldComplete(facts(stored = OnboardingStep.COMPLETED, ai = AiAccess.AVAILABLE)))
  }

  @Test fun availableAiHidesAndCompletesBeforeTheAiStep() {
    // Gemini signed in through agy arrives as AVAILABLE.
    for (stored in listOf(null, OnboardingStep.INTRO, OnboardingStep.NAME)) {
      val f = facts(stored = stored, ai = AiAccess.AVAILABLE)
      assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_AI), OnboardingRules.decide(f))
      assertTrue(OnboardingRules.shouldComplete(f))
    }
  }

  @Test fun theAiStepStaysUntilContinue() {
    // Mid sign-in (unknown while checking), unavailable, or connected: the card stays so Fal can
    // still be added, and only Continue completes it.
    for (ai in AiAccess.entries) {
      val f = facts(stored = OnboardingStep.CONNECT_AI, ai = ai)
      assertEquals(OnboardingDecision.Show(OnboardingStep.CONNECT_AI), OnboardingRules.decide(f))
      assertFalse(OnboardingRules.shouldComplete(f))
    }
    assertTrue(OnboardingRules.canFinish(facts(stored = OnboardingStep.CONNECT_AI, ai = AiAccess.AVAILABLE)))
    assertFalse(OnboardingRules.canFinish(facts(stored = OnboardingStep.CONNECT_AI, ai = AiAccess.UNAVAILABLE)))
    assertFalse(OnboardingRules.canFinish(facts(stored = OnboardingStep.CONNECT_AI, ai = AiAccess.UNKNOWN)))
    assertEquals(OnboardingStep.ALL_SET, OnboardingRules.advance(OnboardingStep.CONNECT_AI, OnboardingAction.FINISH))
    assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_PHONE), OnboardingRules.decide(facts(stored = OnboardingStep.CONNECT_AI, ready = false)))
  }

  @Test fun allSetStillBelongsToTheLiveSurfaceUntilExplicitEntry() {
    for (ai in AiAccess.entries) {
      val f = facts(stored = OnboardingStep.ALL_SET, ai = ai)
      assertEquals(OnboardingDecision.Show(OnboardingStep.ALL_SET), OnboardingRules.decide(f))
      assertFalse(OnboardingRules.shouldComplete(f))
    }
    assertEquals(OnboardingStep.COMPLETED, OnboardingRules.advance(OnboardingStep.ALL_SET, OnboardingAction.EXPLORE))
    assertTrue(OnboardingRules.takesOverHome(OnboardingStep.ALL_SET))
    for (step in listOf(OnboardingStep.INTRO, OnboardingStep.NAME, OnboardingStep.CONNECT_AI)) assertTrue(OnboardingRules.takesOverHome(step))
    assertFalse(OnboardingRules.takesOverHome(null))
    try {
      OnboardingRules.advance(OnboardingStep.CONNECT_AI, OnboardingAction.EXPLORE)
      fail("explore before all set")
    } catch (e: OnboardingException) {
      assertEquals("WRONG_STEP", e.code)
    }
  }

  @Test fun aStartedRunSurvivesAuthenticationButNeverReopensSettledUsers() {
    for (ai in AiAccess.entries) {
      val active = facts(ai = ai).copy(liveInProgress = true)
      assertEquals(OnboardingDecision.Show(OnboardingStep.INTRO), OnboardingRules.decide(active))
      assertFalse(OnboardingRules.shouldComplete(active))
      assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_PHONE), OnboardingRules.decide(active.copy(phoneReady = false)))
      for (step in listOf(OnboardingStep.COMPLETED, OnboardingStep.DISMISSED)) {
        assertTrue(OnboardingRules.decide(active.copy(stored = step)) is OnboardingDecision.Hidden)
      }
      val hidden = active.copy(liveUnavailable = true)
      assertEquals(OnboardingDecision.Hidden("live_unavailable"), OnboardingRules.decide(hidden))
      assertFalse(OnboardingRules.shouldComplete(hidden))
    }
  }

  @Test fun keysFollowTheKeyStoreRules() {
    assertEquals("fal-key-abc", OnboardingRules.key("  fal-key-abc "))
    for (bad in listOf(null, "", "  ", "two words", "a,b", "x".repeat(4097))) {
      try {
        OnboardingRules.key(bad)
        fail("accepted $bad")
      } catch (e: OnboardingException) {
        assertEquals("INVALID_KEY", e.code)
      }
    }
    assertFalse(OnboardingRules.canSaveKey(""))
    assertTrue(OnboardingRules.canSaveKey("fal-key-123"))
  }

  @Test fun theGoogleCodeIsOneTrimmedTokenWithoutSpaces() {
    assertEquals("4/0AbC-dEf_123", OnboardingRules.code("  4/0AbC-dEf_123 \n"))
    for (bad in listOf(null, "", "   ", "two words", "a\tb", "x".repeat(4097))) {
      try {
        OnboardingRules.code(bad)
        fail("accepted code $bad")
      } catch (e: OnboardingException) {
        assertEquals("INVALID_CODE", e.code)
      }
    }
    assertTrue(OnboardingRules.canSubmitCode("4/0AbC"))
    assertFalse(OnboardingRules.canSubmitCode(" "))
  }

  @Test fun agyStateDecidesAiAndTheGeminiChip() {
    assertEquals(AiAccess.AVAILABLE, OnboardingRules.aiAccess("ready"))
    assertEquals(AiAccess.UNAVAILABLE, OnboardingRules.aiAccess("needs_login"))
    assertEquals(AiAccess.UNAVAILABLE, OnboardingRules.aiAccess("agy_missing"))
    for (unsettled in listOf("checking", "unavailable", "", null, "something-new"))
      assertEquals(AiAccess.UNKNOWN, OnboardingRules.aiAccess(unsettled))
    assertEquals(Connection.CONNECTED, OnboardingRules.geminiConnection("ready", "done"))
    for (phase in listOf("starting", "pending", "verifying"))
      assertEquals(Connection.CONNECTING, OnboardingRules.geminiConnection("needs_login", phase))
    assertEquals(Connection.NOT_CONNECTED, OnboardingRules.geminiConnection("needs_login", "failed"))
    assertEquals(Connection.NOT_CONNECTED, OnboardingRules.geminiConnection("agy_missing", "idle"))
    assertEquals(Connection.UNKNOWN, OnboardingRules.geminiConnection("checking", "idle"))
  }

  @Test fun anUnknownAccountKeepsItHiddenAndNeverCompletes() {
    // An existing user whose broker is still starting must not see the card.
    for (stored in listOf(null, OnboardingStep.INTRO, OnboardingStep.NAME)) {
      val f = facts(stored = stored, ai = AiAccess.UNKNOWN)
      assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_AI_UNKNOWN), OnboardingRules.decide(f))
      assertFalse(OnboardingRules.shouldComplete(f))
    }
  }

  @Test fun itWaitsUntilThePhoneIsReady() {
    assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_PHONE), OnboardingRules.decide(facts(ready = false)))
    assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_AI_UNKNOWN), OnboardingRules.decide(facts(ready = false, ai = AiAccess.UNKNOWN)))
  }

  @Test fun anExistingNameSkipsTheNameStep() {
    assertEquals(OnboardingDecision.Show(OnboardingStep.CONNECT_AI), OnboardingRules.decide(facts(stored = OnboardingStep.NAME, nameSet = true)))
    // Memory unreadable: never skip on a guess.
    assertEquals(OnboardingDecision.Show(OnboardingStep.NAME), OnboardingRules.decide(facts(stored = OnboardingStep.NAME, nameSet = null)))
    assertEquals(OnboardingStep.INTRO, OnboardingRules.resolve(OnboardingStep.INTRO, true))
  }

  @Test fun actionsMoveForwardOnlyFromTheirOwnStep() {
    assertEquals(OnboardingStep.NAME, OnboardingRules.advance(OnboardingStep.INTRO, OnboardingAction.SET_UP))
    assertEquals(OnboardingStep.CONNECT_AI, OnboardingRules.advance(OnboardingStep.NAME, OnboardingAction.SUBMIT_NAME))
    // "Skip for now" skips only the name; onboarding goes on to the AI connection.
    assertEquals(OnboardingStep.CONNECT_AI, OnboardingRules.advance(OnboardingStep.NAME, OnboardingAction.SKIP_NAME))
    for ((step, action) in listOf(
      OnboardingStep.NAME to OnboardingAction.SET_UP,
      OnboardingStep.INTRO to OnboardingAction.SKIP_NAME,
      OnboardingStep.CONNECT_AI to OnboardingAction.SUBMIT_NAME,
      OnboardingStep.NAME to OnboardingAction.FINISH,
    )) {
      try {
        OnboardingRules.advance(step, action)
        fail("$action at $step")
      } catch (e: OnboardingException) {
        assertEquals("WRONG_STEP", e.code)
      }
    }
  }

  @Test fun replayShowsEveryStepWithoutClearingExistingConnectionsOrName() {
    for (ai in AiAccess.entries) {
      for (step in listOf(null, OnboardingStep.INTRO, OnboardingStep.NAME, OnboardingStep.CONNECT_AI, OnboardingStep.ALL_SET)) {
        val f = facts(stored = step, ai = ai, nameSet = true).copy(testMode = true)
        assertEquals(OnboardingDecision.Show(step ?: OnboardingStep.INTRO), OnboardingRules.decide(f))
        assertFalse(OnboardingRules.shouldComplete(f))
        assertEquals(ai == AiAccess.AVAILABLE, OnboardingRules.canFinish(f))
        assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_PHONE), OnboardingRules.decide(f.copy(phoneReady = false)))
      }
    }
    assertEquals(OnboardingStep.NAME, OnboardingRules.resolve(OnboardingStep.NAME, true, testMode = true))
    assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_COMPLETED),
      OnboardingRules.decide(facts(stored = OnboardingStep.COMPLETED).copy(testMode = true)))
  }

  @Test fun turningReplayOffRestoresExistingUserRules() {
    val f = facts(stored = OnboardingStep.INTRO, ai = AiAccess.AVAILABLE).copy(testMode = true)
    assertFalse(OnboardingRules.shouldComplete(f))
    assertTrue(OnboardingRules.shouldComplete(f.copy(testMode = false)))
    assertEquals(OnboardingDecision.Hidden(OnboardingRules.HIDDEN_AI), OnboardingRules.decide(f.copy(testMode = false)))
  }

  @Test fun namesFollowMemoryRules() {
    assertEquals("Deki", OnboardingRules.name("  Deki "))
    for (bad in listOf(null, "", "   ", "x".repeat(21))) {
      try {
        OnboardingRules.name(bad)
        fail("accepted $bad")
      } catch (e: OnboardingException) {
        assertEquals("INVALID_NAME", e.code)
      }
    }
    assertFalse(OnboardingRules.canContinue("  "))
    assertTrue(OnboardingRules.canContinue("Dekidiscool"))
    assertFalse(OnboardingRules.isNameSet(OnboardingRules.MEMORY_UNSET_NAME))
    assertFalse(OnboardingRules.isNameSet(""))
    assertTrue(OnboardingRules.isNameSet("Dekidiscool"))
  }

  @Test fun onlyGooglesOwnSignInPageIsOffered() {
    val page = "https://accounts.google.com/o/oauth2/auth?client_id=x&redirect_uri=y"
    assertEquals(page, OnboardingRules.googleSignInPage(page))
    assertEquals("https://accounts.google.com", OnboardingRules.googleSignInPage(" https://accounts.google.com "))
    assertEquals("https://ACCOUNTS.google.com/x", OnboardingRules.googleSignInPage("https://ACCOUNTS.google.com/x"))
  }

  @Test fun aSignInPageOffGooglesHostIsNotOffered() {
    assertNull(OnboardingRules.googleSignInPage(null))
    assertNull(OnboardingRules.googleSignInPage(""))
    assertNull(OnboardingRules.googleSignInPage("http://accounts.google.com/o/oauth2/auth"))
    assertNull(OnboardingRules.googleSignInPage("https://accounts.google.com.example.com/"))
    assertNull(OnboardingRules.googleSignInPage("https://accounts.google.com@example.com/"))
    assertNull(OnboardingRules.googleSignInPage("https://accounts.google.com:8443/"))
    assertNull(OnboardingRules.googleSignInPage("https://example.com/?next=https://accounts.google.com"))
    assertNull(OnboardingRules.googleSignInPage("intent://accounts.google.com/"))
  }
}
