// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import org.json.JSONObject

/**
 * What one invocation is about: the quote label's data and, as [toJson], the `invocationFusion` the broker hands
 * the model as this request's target (HarnessEnvironment: flat fields, at most 2048 bytes, context not instructions).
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

    /** Cuts at a code-point boundary. */
    fun clip(value: String, max: Int): String {
      if (value.codePointCount(0, value.length) <= max) return value
      return value.substring(0, value.offsetByCodePoints(0, max))
    }
  }
}
