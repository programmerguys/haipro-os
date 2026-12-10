// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import android.content.Intent
import org.json.JSONObject

/**
 * What one invocation is about: the quote label's data and, as [toJson], the `invocationFusion` the broker hands
 * the model as this request's target (HarnessEnvironment: flat fields, at most 2048 bytes, context not instructions).
 *
 * The wire format between parts is [toJson] / [fromJson]. An entry part that opens the assistant overlay for a target
 * (FM-4's selection menu and share sheet) [write]s it into the `AssistantOverlayActivity` intent under [EXTRA_TARGET],
 * with the user's cause under [EXTRA_CAUSE]; FM-2 [read]s it in [FusionSeams.overlayTarget]. Neither part references
 * the other.
 */
sealed interface FusionTarget {
  fun toJson(): JSONObject

  data class Screen(val app: String, val title: String, val chars: Int, val hasShot: Boolean) : FusionTarget {
    override fun toJson(): JSONObject = JSONObject().put("type", "screen").put("app", clip(app, 120)).put("title", clip(title, 200))
      .put("chars", chars.coerceAtLeast(0)).put("hasShot", hasShot)
  }

  data class Field(val app: String, val pkg: String, val title: String, val label: String, val writable: Boolean) : FusionTarget {
    override fun toJson(): JSONObject = JSONObject().put("type", "field").put("app", clip(app, 120)).put("pkg", clip(pkg, 200))
      .put("title", clip(title, 200)).put("label", clip(label, 120)).put("writable", writable)
  }

  data class Selection(val app: String, val text: String, val readOnly: Boolean) : FusionTarget {
    override fun toJson(): JSONObject = JSONObject().put("type", "selection").put("app", clip(app, 120))
      .put("text", clip(text, SELECTION_LIMIT)).put("readOnly", readOnly)
  }

  data class Share(val kind: String, val title: String, val subtitle: String, val count: Int) : FusionTarget {
    override fun toJson(): JSONObject = JSONObject().put("type", "share").put("kind", clip(kind, 32)).put("title", clip(title, 200))
      .put("subtitle", clip(subtitle, 200)).put("count", count.coerceAtLeast(0))
  }

  companion object {
    /** The selection text that fits the 2048-byte target with room for the other fields (CJK is 3 bytes each). */
    const val SELECTION_LIMIT = 500

    /** Intent extra (String): a target's [toJson] text. Written by entry parts (FM-4), read by FM-2. */
    const val EXTRA_TARGET = "org.agentos.agent.home.fusion.extra.TARGET"
    /** Intent extra (String): the [FusionSurfaces.Cause] name that opened the overlay (`UserSelectionMenu`, `UserShare`). */
    const val EXTRA_CAUSE = "org.agentos.agent.home.fusion.extra.CAUSE"

    /** Puts [target] and [cause] on [intent] under [EXTRA_TARGET] / [EXTRA_CAUSE]. */
    fun write(intent: Intent, target: FusionTarget, cause: FusionSurfaces.Cause): Intent =
      intent.putExtra(EXTRA_TARGET, target.toJson().toString()).putExtra(EXTRA_CAUSE, cause.name)

    /** The target on [intent], or null (no extra, or not a valid target). */
    fun read(intent: Intent): FusionTarget? = fromText(intent.getStringExtra(EXTRA_TARGET))

    /** The cause on [intent], or null. */
    fun cause(intent: Intent): FusionSurfaces.Cause? =
      intent.getStringExtra(EXTRA_CAUSE)?.let { name -> FusionSurfaces.Cause.values().firstOrNull { it.name == name } }

    /** [fromJson] of JSON text; null for null, garbage, or more than 4096 chars. Never throws. */
    fun fromText(text: String?): FusionTarget? =
      if (text == null || text.length > 4096) null else try { fromJson(JSONObject(text)) } catch (_: org.json.JSONException) { null }

    /**
     * The target [toJson] wrote, or null when `type` is unknown or a field it needs is missing or of the wrong type.
     * Unknown keys are ignored (a newer writer); strings are clipped as [toJson] clips them. Never throws.
     */
    fun fromJson(json: JSONObject): FusionTarget? {
      fun str(key: String, max: Int): String? = (json.opt(key) as? String)?.let { clip(it, max) }
      fun bool(key: String): Boolean? = json.opt(key) as? Boolean
      fun count(key: String): Int? = when (val v = json.opt(key)) {
        is Int -> v.takeIf { it >= 0 }
        is Long -> v.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
        else -> null
      }
      return when (json.opt("type")) {
        "screen" -> Screen(str("app", 120) ?: return null, str("title", 200) ?: return null,
          count("chars") ?: return null, bool("hasShot") ?: return null)
        "field" -> Field(str("app", 120) ?: return null, str("pkg", 200) ?: return null, str("title", 200) ?: return null,
          str("label", 120) ?: return null, bool("writable") ?: return null)
        "selection" -> Selection(str("app", 120) ?: return null, str("text", SELECTION_LIMIT) ?: return null,
          bool("readOnly") ?: return null)
        "share" -> Share(str("kind", 32) ?: return null, str("title", 200) ?: return null,
          str("subtitle", 200) ?: return null, count("count") ?: return null)
        else -> null
      }
    }

    /** Cuts at a code-point boundary. */
    fun clip(value: String, max: Int): String {
      if (value.codePointCount(0, value.length) <= max) return value
      return value.substring(0, value.offsetByCodePoints(0, max))
    }
  }
}
