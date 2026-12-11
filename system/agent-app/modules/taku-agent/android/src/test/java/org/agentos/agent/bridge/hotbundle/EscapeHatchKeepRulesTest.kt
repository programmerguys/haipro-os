package org.agentos.agent.bridge.hotbundle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The escape hatch must survive a minified release: the receiver is reached only through the module
 * manifest, and it is the recovery path when everything else is broken. These tests pin the R8 rules in
 * consumer-rules.pro and the manifest declaration (adb / root only through DUMP) against the real classes.
 */
class EscapeHatchKeepRulesTest {
  private fun upward(relative: String): File = generateSequence(File("").absoluteFile) { it.parentFile }
    .flatMap { sequenceOf(File(it, "modules/taku-agent/android/$relative"), File(it, relative)) }
    .first { it.isFile }

  private val rules: String = upward("consumer-rules.pro")
    .readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

  private fun keepBody(className: String): String? =
    Regex("""-keep class ${Regex.escape(className)}\s*\{([^}]*)\}""").find(rules)?.groupValues?.get(1)

  @Test fun theReceiverAndItsEntryPointsAreKept() {
    val receiver = EscapeHatchReceiver::class.java
    assertTrue(BroadcastReceiver::class.java.isAssignableFrom(receiver))
    assertTrue(Modifier.isPublic(receiver.getConstructor().modifiers))
    receiver.getMethod("onReceive", Context::class.java, Intent::class.java)
    val body = keepBody(receiver.name)
    assertNotNull("consumer-rules.pro keeps ${receiver.name}", body)
    assertTrue(body!!, body.contains("public <init>();"))
    assertTrue(body, body.contains("public void onReceive(android.content.Context, android.content.Intent);"))
  }

  @Test fun theControllerIsKept() {
    val body = keepBody(EscapeHatchController::class.java.name)
    assertNotNull("consumer-rules.pro keeps ${EscapeHatchController::class.java.name}", body)
    assertTrue(body!!, body.contains("*;"))
  }

  @Test fun theManifestReceiverIsAdbOnlyAndHearsBothActions() {
    val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
      .newDocumentBuilder().parse(upward("src/main/AndroidManifest.xml"))
    val ns = "http://schemas.android.com/apk/res/android"
    val receivers = doc.getElementsByTagName("receiver")
    val ours = (0 until receivers.length).map { receivers.item(it) as Element }
      .singleOrNull { it.getAttributeNS(ns, "name") == EscapeHatchReceiver::class.java.name }
    assertNotNull("the module manifest declares ${EscapeHatchReceiver::class.java.name}", ours)
    // DUMP is signature|privileged|development: the adb shell and root hold it, ordinary apps cannot.
    assertEquals("android.permission.DUMP", ours!!.getAttributeNS(ns, "permission"))
    assertEquals("true", ours.getAttributeNS(ns, "exported"))
    val actions = ours.getElementsByTagName("action")
    val names = (0 until actions.length).map { (actions.item(it) as Element).getAttributeNS(ns, "name") }.toSet()
    assertEquals(setOf(EscapeHatchController.ACTION_ESCAPE_TO_GOLDEN_SHELL, EscapeHatchController.ACTION_UNLOCK_GOLDEN_SHELL), names)
  }
}
