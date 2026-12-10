// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import org.agentos.agent.home.fusion.core.FusionPolicy

/** The five things a wheel key can be; [id] is what the policy table, `holdKey` and the Agent call it. */
enum class WheelKey(val id: String) {
  /** Send what was said as a question about this screen. */
  Ask("ask"),
  /** Send what was said with this screen as a picture. */
  Shot("shot"),
  /** The recommended slot: one item of [WheelLayouts.ITEMS], shown on the key. */
  Rec("rec"),
  /** Save this screen; nothing is sent. */
  Save("save"),
  /** Translate this screen; nothing is sent. */
  Translate("tr");

  companion object {
    fun of(id: String?): WheelKey? = values().firstOrNull { it.id == id }
  }
}

/**
 * One hold's wheel: which key sits in which of the five places and what the recommended slot shows until a
 * recommendation arrives. Read once when the hold begins and kept for the whole gesture, so a table pushed while
 * the finger is down never moves a key under it.
 */
data class WheelLayout(
  /** `base`, `web` or `mail`. */
  val name: String,
  /** Left to right; always [VoiceWheel.KEYS] distinct keys. */
  val keys: List<WheelKey>,
  /** The recommended slot's default item. */
  val recDefault: String,
  /** How long a recommendation may take to still be shown, ms. */
  val recommendWaitMs: Long,
) {
  fun keyAt(index: Int): WheelKey? = keys.getOrNull(index)
}

/** Where a hold happens, as far as Home can tell. Anything it cannot tell is left out of the table's inputs. */
data class WheelWhere(
  /** `home` (Taku's desktop is on screen) or `app`. */
  val surface: String,
  /** The app in front, when known. */
  val packageName: String? = null,
  val hasField: Boolean? = null,
  val hasSelection: Boolean? = null,
)

/**
 * Chooses the wheel for a hold from the two policy ports (contract §3.1 / §3.7): `fusion.wheel.layout` (decision:
 * where → `none` / `base` / `web` / `mail`) and `fusion.wheel.params` (each layout's five keys, each layout's
 * default recommended item, the recommendation wait, which packages are browsers and mail apps).
 *
 * The answer is "no wheel" (null: only the two arcs) for `none`, for a layout name this build does not know, and
 * for a key list that is not five distinct known keys. A table can therefore turn the wheel off, and a broken one
 * can only turn it off, never misplace a key. Reads are in-memory; nothing here does I/O.
 */
object WheelLayouts {
  const val NONE = "none"
  const val SURFACE_HOME = "home"
  const val SURFACE_APP = "app"
  val NAMES: Set<String> = setOf("base", "web", "mail")
  /** What the recommended slot can show, in the order the model is offered them. */
  val ITEMS: List<String> = listOf("summary", "reply", "explain")
  /** Shown when a table names an item this build cannot draw. */
  const val FALLBACK_ITEM = "summary"

  /** `browser`, `mail` or `other`, from the two package lists of `fusion.wheel.params`; null without a package. */
  fun appClass(packageName: String?, browsers: String, mailApps: String): String? {
    val name = packageName?.trim().orEmpty()
    if (name.isEmpty()) return null
    return when (name) {
      in packages(browsers) -> "browser"
      in packages(mailApps) -> "mail"
      else -> "other"
    }
  }

  /** The decision table's inputs for [where]; unknown facts are absent, which makes their conditions false. */
  fun inputs(where: WheelWhere, browsers: String, mailApps: String): Map<String, Any?> {
    val inputs = LinkedHashMap<String, Any?>()
    inputs["surface"] = where.surface
    appClass(where.packageName, browsers, mailApps)?.let { inputs["appClass"] = it }
    where.hasField?.let { inputs["hasField"] = it }
    where.hasSelection?.let { inputs["hasSelection"] = it }
    return inputs
  }

  /** The wheel for [where], or null for only the two arcs. */
  fun resolve(where: WheelWhere, policy: FusionPolicy): WheelLayout? {
    val params = policy.params(FusionPolicy.WHEEL_PARAMS)
    // Each read is one volatile read of the slot; a table swapped between two reads would mix two tables, so read
    // again until one table answered every key (a swap is rare, three in a row is not a case worth more).
    repeat(2) {
      val seq = params.tableSeq()
      val layout = read(where, policy, params)
      if (params.tableSeq() == seq) return layout
    }
    return read(where, policy, params)
  }

  private fun read(where: WheelWhere, policy: FusionPolicy, params: com.haipro.live.policy.ParamsView): WheelLayout? {
    val name = policy.decide(FusionPolicy.WHEEL_LAYOUT, inputs(where, params.text("browsers"), params.text("mailApps")))
    if (name !in NAMES) return null
    val keys = parseKeys(params.text(name)) ?: return null
    val item = params.text(name + "Rec").trim().takeIf { it in ITEMS } ?: FALLBACK_ITEM
    return WheelLayout(name, keys, item, params.number("recommendWaitMs").toLong().coerceIn(0L, 5_000L))
  }

  /** Five distinct known keys, left to right, or null. */
  fun parseKeys(text: String): List<WheelKey>? {
    val keys = text.split(',').map { WheelKey.of(it.trim()) ?: return null }
    return keys.takeIf { it.size == VoiceWheel.KEYS && it.toSet().size == VoiceWheel.KEYS }
  }

  private fun packages(list: String): Set<String> = list.split(',').mapNotNullTo(HashSet()) { it.trim().takeIf(String::isNotEmpty) }
}
