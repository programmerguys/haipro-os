// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionTarget

/**
 * May the focused field of this invocation receive a draft (contract §3.4 "资格判定", port
 * `fusion.field.eligibility`)? FM-2 reads the page's AssistStructure into [FusionInvocation.AssistFacts]; this turns
 * the focused editable node into the decision table's inputs, asks the table, and gives FM-2 the quote label's
 * target through [FusionInvocation.fieldResolver] (so FM-3 never references an FM-2 class):
 *
 * - `writable`: a [FusionTarget.Field] with `writable = true`; the quote label shows 「可写回」 and this turn gets the
 *   `propose_field_text` tool (the broker checks the request's target again before it registers anything).
 * - `readonly`: a field target with `writable = false` (the label shows the field, no write-back tool).
 * - `excluded`: null: no field target at all (password, URL bar, search box, numbers, sensitive app, blocked page).
 */
object FieldEligibility {
  enum class Verdict { Writable, Readonly, Excluded }

  // android.text.InputType bits, spelled out so this stays a JVM-testable pure function.
  private const val CLASS_MASK = 0x0000000f
  private const val VARIATION_MASK = 0x00000ff0
  private const val CLASS_TEXT = 1
  private const val CLASS_NUMBER = 2
  private const val CLASS_PHONE = 3
  private const val CLASS_DATETIME = 4
  private const val NUMBER_VARIATION_PASSWORD = 0x10

  private val TEXT_VARIATIONS = mapOf(
    0x00 to "normal", 0x10 to "uri", 0x20 to "emailAddress", 0x30 to "emailSubject", 0x40 to "shortMessage",
    0x50 to "longMessage", 0x60 to "personName", 0x70 to "postalAddress", 0x80 to "password", 0x90 to "visiblePassword",
    0xa0 to "webEditText", 0xb0 to "filter", 0xc0 to "phonetic", 0xd0 to "webEmailAddress", 0xe0 to "webPassword",
  )
  private val PASSWORD_VARIATIONS = setOf("password", "visiblePassword", "webPassword")

  /** The decision table's inputs for one focused node (port `fusion.field.eligibility`, abi 1). */
  fun inputs(facts: FusionInvocation.AssistFacts, sensitive: (String) -> Boolean = FieldSensitiveApps::contains): Map<String, Any?> {
    val node = facts.focusedEditable
    val type = node?.inputType ?: 0
    val inputClass = when (type and CLASS_MASK) {
      CLASS_TEXT -> "text"
      CLASS_NUMBER -> "number"
      CLASS_PHONE -> "phone"
      CLASS_DATETIME -> "datetime"
      else -> "unknown"
    }
    val variation = if (inputClass == "text") TEXT_VARIATIONS[type and VARIATION_MASK] ?: "unknown" else "normal"
    val numberPassword = inputClass == "number" && (type and VARIATION_MASK) == NUMBER_VARIATION_PASSWORD
    return mapOf(
      "password" to (node?.password == true || variation in PASSWORD_VARIATIONS || numberPassword),
      "inputClass" to inputClass,
      "variation" to variation,
      "idHint" to idHint(node?.idHint.orEmpty()),
      "sensitiveApp" to sensitive(facts.packageName),
      "assistBlocked" to facts.assistBlocked,
      "webEditor" to (node?.webEditor == true),
    )
  }

  /**
   * The view id's words, as the table knows them: `search` (search boxes) and `url` (address bars: `url`,
   * `omnibox`, `address`, `location_bar`); anything else is `other`.
   */
  fun idHint(id: String): String {
    val name = id.substringAfterLast('/').lowercase()
    return when {
      name.contains("search") || name.contains("query") -> "search"
      name.contains("url") || name.contains("omnibox") || name.contains("address") || name.contains("location_bar") -> "url"
      else -> "other"
    }
  }

  /** The table's verdict for [facts]; no focused editable node is always excluded. Unknown outputs exclude. */
  fun verdict(facts: FusionInvocation.AssistFacts, decide: (Map<String, Any?>) -> String,
              sensitive: (String) -> Boolean = FieldSensitiveApps::contains): Verdict {
    if (facts.focusedEditable == null) return Verdict.Excluded
    return when (decide(inputs(facts, sensitive))) {
      "writable" -> Verdict.Writable
      "readonly" -> Verdict.Readonly
      else -> Verdict.Excluded
    }
  }

  /** [FusionInvocation.fieldResolver]: the field target for the quote label and `invocationFusion`, or null. */
  fun resolve(facts: FusionInvocation.AssistFacts, policy: FusionPolicy,
              sensitive: (String) -> Boolean = FieldSensitiveApps::contains): FusionTarget.Field? {
    val node = facts.focusedEditable ?: return null
    val verdict = verdict(facts, { policy.decide(FusionPolicy.FIELD_ELIGIBILITY, it) }, sensitive)
    if (verdict == Verdict.Excluded) return null
    return FusionTarget.Field(
      app = facts.appName.ifBlank { facts.packageName },
      pkg = facts.packageName,
      title = facts.windowTitle,
      label = node.label,
      writable = verdict == Verdict.Writable,
    )
  }
}
