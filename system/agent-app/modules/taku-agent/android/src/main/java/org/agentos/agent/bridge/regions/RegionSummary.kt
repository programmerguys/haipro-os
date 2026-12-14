package org.agentos.agent.bridge.regions

import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.json.JSONObject

/** A catalog entry is descriptive only. No program text, UI node IDs, input state or actions. */
data class RegionSummary(
  val target: String,
  val installed: Boolean,
  val title: String?,
  val revision: String,
  val automatic: Boolean = false,
  val tools: Map<String, String> = emptyMap(),
) {
  internal fun json() = JSONObject().put("target", target).put("installed", installed)
    .put("title", title ?: JSONObject.NULL).put("revision", revision)
    .apply {
      if (automatic) put("automatic", true)
      if (tools.isNotEmpty()) put("tools", JSONObject(tools))
    }

  internal companion object {
    private fun exports(unit: JSONObject): Map<String, String> = unit.optJSONObject("tools")?.let { out ->
      out.keys().asSequence().associateWith { out.getString(it) }
    }.orEmpty()

    fun absent(target: String) = RegionSummary(target, false, null, "builtin")

    /** Explicit titles are public names supplied at publish time. Omit them to use rendered text. */
    fun titleArgument(args: JSONObject): String? {
      if (args.isNull("title")) return null
      val value = args.opt("title") as? String
      return requireNotNull(label(value)) { "INVALID_REGION_TITLE" }
    }

    private fun label(value: String?): String? = value?.trim()?.takeIf { name ->
      name.length in 1..64 && name.none { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
    }

    fun read(target: String, verified: String?, metadata: JSONObject?): RegionSummary {
      if (verified == null) return absent(target)
      val program = JSONObject(verified)
      if (program.optInt("abi") != 1 || program.optString("target") != target ||
        program.opt("source") !is String) return absent(target)
      val revision = sha256Hex(verified.toByteArray())
      if (program.getString("source").isBlank()) return RegionSummary(target, false, null, revision)
      val last = metadata?.takeIf { it.optString("revision") == revision }?.opt("title") as? String
      return RegionSummary(target, true, label(program.opt("title") as? String) ?: label(last), revision, program.optBoolean("automatic"), exports(program))
    }

    /** Only learn a fallback name from a successfully committed, non-sensitive display.
     * A subsequent redraw of the same program shouldn't rename the saved item after every tap. */
    fun rendered(target: String, revision: String, verified: String?, scene: RegionScene?,
      prior: RegionSummary?): RegionSummary {
      if (scene == null || verified == null) return RegionSummary(target, false, null, revision)
      val unit = JSONObject(verified)
    val auto = unit.optBoolean("automatic")
    val title = label(unit.opt("title") as? String)
      if (title != null) return RegionSummary(target, true, title, revision, auto, exports(unit))
      val text = scene.nodes.firstOrNull { it.kind == "text" && it.mayPaint(scene.width, scene.height.toFloat()) }
      if (text == null || text.sensitive) return RegionSummary(target, true, null, revision, auto, exports(unit))
      val old = prior?.takeIf { it.revision == revision }?.title
      return RegionSummary(target, true, old ?: label(text.text), revision, auto, exports(unit))
    }
  }
}
