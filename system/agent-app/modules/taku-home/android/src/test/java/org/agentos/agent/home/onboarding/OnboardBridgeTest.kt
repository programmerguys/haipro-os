// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.onboarding

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OnboardBridgeTest {
  @get:Rule val folder = TemporaryFolder()
  private val file by lazy { File(folder.root, "draft.json") }
  private val store by lazy { OnboardStore(file) }
  private val intro = OnboardingFacts(null, true, AiAccess.UNAVAILABLE, null)

  private fun rejects(code: String, action: () -> Unit) {
    assertEquals(code, assertThrows(OnboardingException::class.java, action).code)
  }

  @Test fun firstReadAndHotReloadKeepOnlyTheVersionedAnswers() {
    val empty = store.read().response(intro)
    assertEquals(0, empty.getInt("revision"))
    assertTrue(empty.getBoolean("active"))
    assertEquals(0, empty.getJSONObject("state").length())
    val answers = parseOnboardObject("""{"path":["音乐","A"],"n":2,"meta":{"back":true},"ai":"ready"}""")
    store.save(0, answers, intro)
    answers.put("n", 999)
    val restored = OnboardStore(file).read().response(intro)
    assertEquals(setOf("ok", "revision", "state", "active"), restored.keys().asSequence().toSet())
    assertEquals(1, restored.getInt("revision"))
    assertEquals(2, restored.getJSONObject("state").getInt("n"))
    assertEquals("音乐", restored.getJSONObject("state").getJSONArray("path").getString(0))
    store.enter(1, intro) { assertEquals(OnboardingStep.DISMISSED, it) }
    assertFalse(store.read().response(intro.copy(stored = OnboardingStep.DISMISSED)).getBoolean("active"))
  }

  @Test fun twoWritersReadingOneVersionCanOnlyCommitOnce() {
    val workers = Executors.newFixedThreadPool(2)
    val start = CountDownLatch(1)
    try {
      val attempts = listOf("RN", "provider").map { writer ->
        workers.submit(Callable {
          start.await()
          try { store.save(0, JSONObject().put("writer", writer), intro); writer }
          catch (e: OnboardingException) { e.code }
        })
      }
      start.countDown()
      val results = attempts.map { it.get() }
      assertEquals(1, results.count { it == "REVISION_CONFLICT" })
      val final = OnboardStore(file).read()
      assertEquals(1, final.revision)
      assertEquals(results.single { it != "REVISION_CONFLICT" }, final.state.getString("writer"))
      rejects("REVISION_CONFLICT") { store.enter(0, intro) { error("stale enter") } }
    } finally {
      workers.shutdownNow()
    }
  }

  @Test fun resetRevokesTheOldRunEvenWhenTheNewIntroLooksIdentical() {
    store.save(0, JSONObject().put("choice", 1), intro)
    store.reset { assertEquals(OnboardingStep.INTRO, it) }
    val fresh = OnboardStore(file).read()
    assertEquals(2, fresh.revision)
    assertEquals(0, fresh.state.length())
    rejects("REVISION_CONFLICT") { store.save(1, JSONObject(), intro) }
    rejects("REVISION_CONFLICT") { store.enter(1, intro) { error("stale enter") } }
    store.reset {}
    assertEquals(3, store.read().revision)
  }

  @Test fun failedSettingUpdateRetainsAnswersAndBaseRevision() {
    store.save(0, JSONObject().put("choice", 1), intro)
    rejects("SETTINGS_WRITE_FAILED") {
      store.reset { throw OnboardingException("SETTINGS_WRITE_FAILED", "test") }
    }
    assertEquals(1, store.read().revision)
    assertEquals(1, store.read().state.getInt("choice"))
  }

  @Test fun anInterruptedOrFailedWriteCannotReplaceTheLastGoodAnswers() {
    store.save(0, JSONObject().put("choice", 1), intro)
    val staging = File(folder.root, "draft.json.new")
    staging.writeText("{")
    assertEquals(1, OnboardStore(file).read().state.getInt("choice"))
    assertTrue(staging.delete())
    assertTrue(staging.mkdir())
    rejects("STATE_WRITE_FAILED") { store.save(1, JSONObject().put("choice", 2), intro) }
    assertEquals(1, OnboardStore(file).read().revision)
    assertEquals(1, store.read().state.getInt("choice"))
  }

  @Test fun everyVisibleStepResumesAndEntersBasedOnActualAccountState() {
    for (step in listOf(OnboardingStep.INTRO, OnboardingStep.NAME, OnboardingStep.CONNECT_AI, OnboardingStep.ALL_SET)) {
      for (ai in AiAccess.entries) {
        val facts = intro.copy(stored = step, ai = ai, liveInProgress = true)
        assertTrue(store.read().response(facts).getBoolean("active"))
        val saved = store.save(store.read().revision, JSONObject().put("step", step.id), facts)
        var terminal: OnboardingStep? = null
        store.enter(saved.revision, facts) { terminal = it }
        assertEquals(if (ai == AiAccess.AVAILABLE) OnboardingStep.COMPLETED else OnboardingStep.DISMISSED, terminal)
      }
    }
  }

  @Test fun cannotWriteWhenHiddenOrAlreadySettled() {
    val other = OnboardingStep.entries.filter { OnboardingRules.isTerminal(it) }.map { intro.copy(stored = it, liveInProgress = true) }
    for (facts in other + listOf(intro.copy(phoneReady = false), intro.copy(ai = AiAccess.UNKNOWN),
      intro.copy(liveInProgress = true, liveUnavailable = true),
      intro.copy(ai = AiAccess.AVAILABLE), intro.copy(testMode = true, phoneReady = false))) {
      assertFalse(store.read().response(facts).getBoolean("active"))
      rejects("WRONG_STEP") { store.save(0, JSONObject(), facts) }
      rejects("WRONG_STEP") { store.enter(0, facts) { error("inactive enter") } }
    }
    assertFalse(file.exists())
  }

  @Test fun replayCompletesOnlyWithAnActualConnectionAndDoesNotChangeOrdinaryRules() {
    for (ai in AiAccess.entries) {
      var written: OnboardingStep? = null
      store.enter(0, intro.copy(testMode = true, ai = ai)) { written = it }
      assertEquals(if (ai == AiAccess.AVAILABLE) OnboardingStep.COMPLETED else OnboardingStep.DISMISSED, written)
    }
    rejects("WRONG_STEP") { OnboardingRules.dismiss(OnboardingStep.INTRO) }
  }

  @Test fun rejectsInvalidOrExcessiveStateAndCorruptVersions() {
    for (raw in listOf("[]", "1", "null", "{}{}", "{", """{"k":""" + "[".repeat(32) + "]".repeat(32) + "}")) {
      rejects("INVALID_STATE") { parseOnboardObject(raw) }
    }
    val unicode = JSONObject().put("long", "界".repeat(11000))
    rejects("STATE_TOO_LARGE") { parseOnboardObject(unicode.toString()) }
    rejects("STATE_TOO_LARGE") { store.save(0, unicode, intro) }
    rejects("INVALID_ARGUMENT") { store.save(-1, JSONObject(), intro) }
    file.writeText("""{"revision":"0","state":{}}""")
    rejects("STATE_READ_FAILED") { store.save(0, JSONObject(), intro) }
    assertTrue(file.readText().contains("\"0\""))
  }

  @Test fun stringPunctuationDoesNotCountTowardsDepthAndEnvelopeCannotBypassTheLimit() {
    val edge = """{"s":"斜线/引号\"和[括号]","v":""" + "[".repeat(31) + "]".repeat(31) + "}"
    store.save(0, parseOnboardObject(edge), intro)
    assertEquals("斜线/引号\"和[括号]", OnboardStore(file).read().state.getString("s"))
    rejects("INVALID_STATE") {
      parseOnboardObject("""{"state":{"tooDeep":""" + edge + "}}", envelope = true)
    }
  }
}
