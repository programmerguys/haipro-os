// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import java.io.File
import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldEligibilityTest {
  private val policy = FusionPolicy.builtin()

  private fun facts(inputType: Int, idHint: String = "", password: Boolean = false, pkg: String = "com.ss.android.lark",
                    blocked: Boolean = false, web: Boolean = false) = FusionInvocation.AssistFacts(
    appName = "飞书", packageName = pkg, windowTitle = "Ricky", visibleChars = 120, assistBlocked = blocked,
    focusedEditable = FusionInvocation.EditableNode("发送给 Ricky", inputType, idHint, password, web, 0),
  )

  /** Appendix B's table, written as a function: the reference the built-in table must match cell by cell. */
  private fun reference(i: Map<String, Any?>): String = when {
    i["assistBlocked"] == true -> "excluded"
    i["sensitiveApp"] == true -> "excluded"
    i["password"] == true -> "excluded"
    i["inputClass"] in setOf("number", "phone", "datetime") -> "excluded"
    i["variation"] in setOf("uri", "filter", "password", "visiblePassword", "webPassword") -> "excluded"
    i["idHint"] in setOf("search", "url") -> "excluded"
    i["inputClass"] == "text" -> "writable"
    else -> "readonly"
  }

  @Test fun builtInTableMatchesAppendixBForEveryInputCombination() {
    val variations = listOf("normal", "uri", "emailAddress", "emailSubject", "shortMessage", "longMessage", "personName",
      "postalAddress", "password", "visiblePassword", "webEditText", "filter", "phonetic", "webEmailAddress", "webPassword", "unknown")
    var cells = 0
    for (password in listOf(true, false)) for (sensitive in listOf(true, false)) for (blocked in listOf(true, false))
      for (web in listOf(true, false)) for (inputClass in listOf("text", "number", "phone", "datetime", "unknown"))
        for (variation in variations) for (idHint in listOf("search", "url", "other")) {
          val inputs = mapOf("password" to password, "inputClass" to inputClass, "variation" to variation, "idHint" to idHint,
            "sensitiveApp" to sensitive, "assistBlocked" to blocked, "webEditor" to web)
          assertEquals("cell $inputs", reference(inputs), policy.decide(FusionPolicy.FIELD_ELIGIBILITY, inputs))
          cells++
        }
    assertEquals(3840, cells)
  }

  @Test fun inputTypeBitsBecomeTableInputs() {
    // TYPE_CLASS_TEXT | TYPE_TEXT_FLAG_MULTI_LINE | TYPE_TEXT_FLAG_CAP_SENTENCES: an ordinary chat box.
    val chat = FieldEligibility.inputs(facts(0x00000001 or 0x00020000 or 0x00004000), sensitive = { false })
    assertEquals("text", chat["inputClass"])
    assertEquals("normal", chat["variation"])
    assertEquals(false, chat["password"])
    assertEquals("other", chat["idHint"])
    assertEquals("password", FieldEligibility.inputs(facts(0x00000081), sensitive = { false })["variation"])
    assertEquals(true, FieldEligibility.inputs(facts(0x00000081), sensitive = { false })["password"])
    assertEquals(true, FieldEligibility.inputs(facts(0x000000e1), sensitive = { false })["password"]) // web password
    assertEquals(true, FieldEligibility.inputs(facts(0x00000012), sensitive = { false })["password"]) // number password
    assertEquals("uri", FieldEligibility.inputs(facts(0x00000011), sensitive = { false })["variation"])
    assertEquals("phone", FieldEligibility.inputs(facts(0x00000003), sensitive = { false })["inputClass"])
    assertEquals("datetime", FieldEligibility.inputs(facts(0x00000004), sensitive = { false })["inputClass"])
    assertEquals("unknown", FieldEligibility.inputs(facts(0), sensitive = { false })["inputClass"])
    assertEquals(true, FieldEligibility.inputs(facts(1, password = true), sensitive = { false })["password"])
    assertEquals(true, FieldEligibility.inputs(facts(1, web = true), sensitive = { false })["webEditor"])
  }

  @Test fun idHints() {
    assertEquals("search", FieldEligibility.idHint("com.tencent.mm:id/search_src_text"))
    assertEquals("url", FieldEligibility.idHint("com.android.chrome:id/url_bar"))
    assertEquals("url", FieldEligibility.idHint("org.mozilla.firefox:id/mozac_browser_toolbar_url_view"))
    assertEquals("url", FieldEligibility.idHint("com.sec.android.app.sbrowser:id/location_bar_edit_text"))
    assertEquals("url", FieldEligibility.idHint("omnibox"))
    assertEquals("other", FieldEligibility.idHint("com.ss.android.lark:id/input_edit"))
    assertEquals("other", FieldEligibility.idHint(""))
  }

  @Test fun resolveGivesTheQuoteLabelTarget() {
    val chat = FieldEligibility.resolve(facts(0x00020001), policy, sensitive = { false })!!
    assertTrue(chat.writable)
    assertEquals("com.ss.android.lark", chat.pkg)
    assertEquals("飞书", chat.app)
    assertEquals("Ricky", chat.title)
    assertEquals("field", chat.toJson().getString("type"))
    // A custom editor that reports no input type: shown, not writable.
    val custom = FieldEligibility.resolve(facts(0), policy, sensitive = { false })!!
    assertFalse(custom.writable)
    // Excluded: no target at all (no 「可写回」, no field in invocationFusion).
    assertNull(FieldEligibility.resolve(facts(0x00000081), policy, sensitive = { false }))
    assertNull(FieldEligibility.resolve(facts(1, idHint = "com.android.chrome:id/url_bar"), policy, sensitive = { false }))
    assertNull(FieldEligibility.resolve(facts(1, idHint = "search_box"), policy, sensitive = { false }))
    assertNull(FieldEligibility.resolve(facts(0x00000002), policy, sensitive = { false }))
    assertNull(FieldEligibility.resolve(facts(1, pkg = "com.eg.android.AlipayGphone"), policy))
    assertNull(FieldEligibility.resolve(facts(1, blocked = true), policy, sensitive = { false }))
    assertNull(FieldEligibility.resolve(facts(1).copy(focusedEditable = null), policy, sensitive = { false }))
  }

  @Test fun sensitiveAppListMatchesTheBroker() {
    val source = generateSequence(File("").absoluteFile) { it.parentFile }
      .map { File(it, "system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java") }.first { it.isFile }.readText()
    val block = source.substringAfter("DEFAULT_SENSITIVE_PACKAGES = List.of(").substringBefore(");")
    val broker = Regex("\"([^\"]+)\"").findAll(block).map { it.groupValues[1] }.toSet()
    assertTrue(broker.size > 20)
    assertEquals(broker, FieldSensitiveApps.PACKAGES)
  }
}
