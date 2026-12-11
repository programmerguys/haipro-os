package org.agentos.agent.bridge.livehosts.lock

import android.media.AudioManager
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LockCanvasStoreTest {
  private lateinit var dir: File
  private lateinit var store: LockCanvasStore

  @Before fun setUp() {
    dir = Files.createTempDirectory("lock").toFile()
    store = LockCanvasStore(dir)
  }

  @Test fun themeDefaultsPersistsAndRefusesUnknownNames() {
    assertEquals("swiss", store.theme())
    val heard = mutableListOf<String>()
    val off = store.onTheme { heard += it }
    assertTrue(store.setTheme("noir").getBoolean("ok"))
    assertEquals("noir", LockCanvasStore(dir).theme())
    assertEquals("THEME_UNKNOWN", store.setTheme("../../etc").getString("error"))
    assertEquals("THEME_UNKNOWN", store.setTheme(null).getString("error"))
    off()
    store.setTheme("eink")
    assertEquals(listOf("noir"), heard)
    File(dir, LockCanvasStore.THEME_FILE).writeText("{\"theme\":\"hacker\"}")
    assertEquals("swiss", store.theme())
  }

  @Test fun statusIsRedactedBeforeItIsStoredOrSent() {
    val heard = mutableListOf<JSONObject>()
    store.onStatus { heard += it }
    val raw = JSONObject()
      .put("agent", "working")
      .put("headline", "Your code is 482913, call +86 138-0013-8000 or mail a@b.co, pay ¥1,200 at https://pay.example/x?t=1")
      .put("todos", org.json.JSONArray()
        .put(JSONObject().put("title", "Wire 99999 to Bob").put("due", "18:00"))
        .put(JSONObject().put("title", "").put("due", "09:00"))
        .put(JSONObject().put("title", "Review plan").put("due", "tomorrow"))
        .put(JSONObject().put("title", "Third"))
        .put(JSONObject().put("title", "Fourth is dropped")))
    assertTrue(store.publishStatus(raw.toString()))
    val saved = store.status()
    val headline = saved.getString("headline")
    for (leak in listOf("482913", "138", "8000", "a@b.co", "1,200", "https", "pay.example")) assertFalse(leak, headline.contains(leak))
    assertTrue(headline.length <= LockCanvasStore.HEADLINE_MAX)
    val todos = saved.getJSONArray("todos")
    assertEquals(3, todos.length())
    assertEquals("Wire ••• to Bob", todos.getJSONObject(0).getString("title"))
    assertEquals("18:00", todos.getJSONObject(0).getString("due"))
    assertTrue(todos.getJSONObject(1).isNull("due"))
    assertEquals(saved.toString(), heard.single().toString())
    // What reached the disk is the sanitized copy, not the raw one.
    assertFalse(File(dir, LockCanvasStore.STATUS_FILE).readText().contains("482913"))
  }

  @Test fun junkStatusIsRefusedAndAHandWrittenFileIsSanitizedOnRead() {
    assertFalse(store.publishStatus("not json"))
    assertFalse(store.publishStatus(null))
    assertEquals("offline", store.status().getString("agent"))
    File(dir, LockCanvasStore.STATUS_FILE).writeText("{\"agent\":\"root\",\"headline\":\"PIN 123456\"}")
    val status = store.status()
    assertEquals("offline", status.getString("agent"))
    assertEquals("PIN •••", status.getString("headline"))
  }

  @Test fun redactionMatchesTheJsRules() {
    assertEquals("", LockCanvasStore.redact(42))
    assertEquals("Meet at 9", LockCanvasStore.redact("  Meet\n at   9 "))
    assertEquals("Code •••", LockCanvasStore.redact("Code 1234"))
    assertEquals("x".repeat(27) + "…", LockCanvasStore.redact("x".repeat(40), 28))
  }

  @Test fun theCanvasRefusesToOpenDuringACall() {
    assertNull(LockCanvasSafety.refusal(AudioManager.MODE_NORMAL))
    assertEquals("ringing", LockCanvasSafety.refusal(AudioManager.MODE_RINGTONE))
    assertEquals("in-call", LockCanvasSafety.refusal(AudioManager.MODE_IN_CALL))
    assertEquals("in-call", LockCanvasSafety.refusal(AudioManager.MODE_IN_COMMUNICATION))
    for (mode in 4..6) assertEquals("in-call", LockCanvasSafety.refusal(mode))
  }

  @Test fun theJsSurfaceHasNoUnlockCredentialCallOrDialFunction() {
    assertTrue("handBackToUnlock" in LockCanvasSafety.JS_FUNCTIONS)
    val forbidden = Regex("pin|password|passcode|pattern|credential|biometric|fingerprint|face|dismiss|keyguard|^unlock|call|dial|emergency|telecom", RegexOption.IGNORE_CASE)
    for (name in LockCanvasSafety.JS_FUNCTIONS) assertFalse(name, forbidden.containsMatchIn(name))
  }
}
