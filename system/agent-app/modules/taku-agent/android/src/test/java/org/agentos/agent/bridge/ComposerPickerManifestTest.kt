package org.agentos.agent.bridge

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/**
 * The trampoline's manifest contract and its wiring. The library manifest merges into the app (the
 * config plugins never touch activities), so this file is what the APK declares.
 */
class ComposerPickerManifestTest {
  private val android = "http://schemas.android.com/apk/res/android"
  private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
    .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
  private val sources = File("src/main/java/org/agentos/agent/bridge")

  private fun activity(name: String): Element? {
    val nodes = manifest.getElementsByTagName("activity")
    return (0 until nodes.length).map { nodes.item(it) as Element }.firstOrNull { it.getAttributeNS(android, "name") == name }
  }

  @Test fun theTrampolineIsPrivateTaskLessAndTransparent() {
    val host = activity(ComposerPickerHostActivity::class.java.name)
    assertNotNull("ComposerPickerHostActivity must be declared", host)
    host!!
    assertEquals("false", host.getAttributeNS(android, "exported"))
    // Present and empty: a missing attribute would inherit the package affinity, the conversation Activity's task.
    assertTrue(host.hasAttributeNS(android, "taskAffinity"))
    assertEquals("", host.getAttributeNS(android, "taskAffinity"))
    assertEquals("true", host.getAttributeNS(android, "excludeFromRecents"))
    assertEquals("true", host.getAttributeNS(android, "autoRemoveFromRecents"))
    assertEquals("standard", host.getAttributeNS(android, "launchMode"))
    assertNotEquals("noHistory would drop the picker's result", "true", host.getAttributeNS(android, "noHistory"))
    assertEquals("@android:style/Theme.Translucent.NoTitleBar", host.getAttributeNS(android, "theme"))
    assertEquals(0, host.getElementsByTagName("intent-filter").length)
    assertTrue(host.getAttributeNS(android, "configChanges").split('|').containsAll(listOf("orientation", "screenSize", "uiMode", "density")))
  }

  @Test fun theModuleRoutesEveryPickNotOverAResumedConversationThroughTheTrampoline() {
    val module = File(sources, "TakuAgentModule.kt").readText()
    assertTrue(module.contains("val conversation = conversationActivity()?.takeIf { it === appContext.currentActivity && isResumed(it) }"))
    assertTrue(module.contains("composerPicker.pick(null, appContext.reactContext?.applicationContext, kind, threadId, expectedRevision, null, promise)"))
    assertTrue(module.contains("Lifecycle.State.RESUMED"))
  }

  @Test fun thePickerNeverOutlivesNorLeavesItsTrampolineBehind() {
    val picker = File(sources, "ComposerPicker.kt").readText()
    // Busy is checked before either host, so a second tap never starts a second trampoline.
    assertTrue(picker.indexOf("PICKER_BUSY") < picker.indexOf("pickHosted(hostContext!!.applicationContext"))
    assertTrue(picker.contains("main.postDelayed(arrival, ComposerPickerRules.ARRIVAL_TIMEOUT_MS)"))
    // Cleared for any reason (answer, cancel, failure, timeout, hot cut): the trampoline finishes too.
    val clear = picker.substring(picker.indexOf("private fun clear(request: Pending)"))
    assertTrue(clear.substring(0, clear.indexOf("\n  }")).contains("finishHost(request)"))
    // The selection in hand: Home comes back while it is attached.
    val result = picker.substring(picker.indexOf("private fun onActivityResult("))
    assertTrue(result.substring(0, result.indexOf("background.launch")).contains("finishHost(request)"))
    // The conversation Activity never collects, nor cancels, a trampoline's pick.
    assertTrue(picker.contains("if (request.hosted || request.activity != null || request.transfer != null) return"))
    assertTrue(picker.contains("pending?.takeIf { !it.hosted && it.activity === activity }"))
    assertTrue(picker.contains("store.getBoolean(\"hosted\", false)"))
    val hostActivity = File(sources, "ComposerPickerHosting.kt").readText()
    assertTrue(hostActivity.contains("if (!ComposerPickerHosting.arrived(this)) finish()"))
    assertTrue(hostActivity.contains("ComposerPickerHosting.departed(this)"))
  }
}
