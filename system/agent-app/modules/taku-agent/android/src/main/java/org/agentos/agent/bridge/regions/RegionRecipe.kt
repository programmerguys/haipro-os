package org.agentos.agent.bridge.regions

import org.json.JSONObject

/** Storage identity is independent of the Android window that happens to display it. */
object RegionIdentity {
  private val slug = Regex("cap\\.[a-z][a-z0-9_-]{0,47}")
  fun personal(name: String) = slug.matches(name)
  fun desktop(name: String) = name == "home" || name == "feed" || name == "feed.end" || personal(name)
  fun valid(name: String) = desktop(name) || name == "chat"
}

/** Author source remains readable. A patch transfers only changed functions but the verified
 * slot always contains the complete, independently recoverable program, bindings and schedule. */
internal object RegionRecipe {
  private val key = Regex("[A-Za-z][A-Za-z0-9_]{0,47}")
  private val editable = setOf("source", "title", "modules", "inputs", "background", "automatic", "tools")

  fun build(name: String, args: JSONObject, previous: String? = null, publisher: JSONObject? = null): String {
    require(RegionIdentity.valid(name)) { "UNKNOWN_TARGET" }
    val result = previous?.let(::JSONObject) ?: JSONObject().put("abi", 1).put("target", name)
    require(result.optString("target") == name && result.optInt("abi") == 1) { "DOMAIN_MISMATCH" }
    if (previous != null) {
      require(result.optString("source").isNotEmpty()) { "NO_PROGRAM" }
      require(editable.any { args.has(it) }) { "EMPTY_PATCH" }
    }
    if (args.has("source")) result.put("source", (args.opt("source") as? String)?.trim().orEmpty())
    val source = result.optString("source")
    require(source.length in 6..32768 && source.toByteArray().size <= 49152) { "INVALID_SOURCE" }
    if (args.has("title")) result.put("title", RegionSummary.titleArgument(args))
    if (args.has("modules")) {
      val modules = result.optJSONObject("modules") ?: JSONObject()
      val delta = args.getJSONObject("modules")
      for (id in delta.keys().asSequence().sorted()) {
        require(key.matches(id) && id !in setOf("prototype", "constructor")) { "BAD_MODULE" }
        if (delta.isNull(id)) modules.remove(id) else {
          val code = (delta.opt(id) as? String)?.trim().orEmpty()
          require(code.length in 3..24576) { "BAD_MODULE" }
          modules.put(id, code)
        }
      }
      require(modules.length() <= 32) { "MODULE_LIMIT" }
      if (modules.length() == 0) result.remove("modules") else result.put("modules", modules)
    }
    if (args.has("tools")) {
      val tools = args.getJSONObject("tools")
      if (tools.length() == 0) result.remove("tools") else result.put("tools", tools)
    }
    result.optJSONObject("tools")?.let { tools ->
      require(RegionIdentity.personal(name) && tools.length() <= 8) { "BAD_TOOL_EXPORT" }
      for (id in tools.keys()) {
        require(key.matches(id) && result.optJSONObject("modules")?.has(id) == true) { "BAD_TOOL_EXPORT" }
        val label = tools.opt(id) as? String
        require(label != null && label.isNotBlank() && label.length <= 120 &&
          label.none { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) { "BAD_TOOL_LABEL" }
      }
    }
    if (args.has("inputs")) {
      val normalized = RegionInputs.normalize(args.getJSONObject("inputs"))
      if (normalized.length() == 0) result.remove("inputs") else result.put("inputs", normalized)
    }
    if (args.has("background")) {
      val normalized = RegionBackground.normalize(args.getJSONObject("background"))
      require(name != "chat" || normalized.length() == 0) { "BACKGROUND_TARGET" }
      if (normalized.length() == 0) result.remove("background") else result.put("background", normalized)
    }
    if (args.has("automatic")) {
      require(RegionIdentity.personal(name) && args.opt("automatic") is Boolean) { "AUTOMATIC_TARGET" }
      if (args.getBoolean("automatic")) result.put("automatic", true) else result.remove("automatic")
    }
    // A patch cannot silently shed a previous third-party publisher's revocable grant.
    if (publisher != null) {
      val original = result.optJSONObject("publisher")
      require(original == null || original.optString("identity") == publisher.optString("identity")) { "PUBLISHER_MISMATCH" }
      result.put("publisher", publisher)
    }
    val signed = result.toString()
    require(signed.toByteArray().size <= 60000 && executable(result).toByteArray().size <= 60000) { "PROGRAM_TOO_LARGE" }
    return signed
  }

  fun executable(record: JSONObject): String {
    val entry = record.getString("source")
    val modules = record.optJSONObject("modules") ?: return entry
    // This source is evaluated only in the isolated interpreter. No string is evaluated by the host.
    return buildString {
      append("(input=>{const modules=Object.create(null);\n")
      for (id in modules.keys().asSequence().sorted()) {
        require(key.matches(id)) { "BAD_MODULE" }
        append("modules.").append(id).append("=(\n")
          .append(modules.getString(id).removeSuffix(";")).append("\n);")
        append("if(typeof modules.").append(id).append("!=='function')throw Error('BAD_MODULE');\n")
      }
      append("input.modules=Object.freeze(modules);return (\n")
        .append(entry.removeSuffix(";")).append("\n)(input)})")
    }
  }

  /** Export is opt-in. No shell, callbacks or user gestures exist in a tool invocation. */
  fun callable(record: JSONObject, id: String): String {
    require(key.matches(id) && record.optJSONObject("tools")?.has(id) == true &&
      record.optJSONObject("modules")?.has(id) == true) { "UNKNOWN_TOOL" }
    val copy = JSONObject(record.toString())
    copy.put("source", "(input)=>({value:input.modules.$id(input.args,input)})")
    return executable(copy)
  }

  fun describe(program: String?, destination: JSONObject, full: Boolean) {
    val unit = program?.let(::JSONObject) ?: JSONObject()
    destination.put("automatic", unit.optBoolean("automatic"))
      .put("tools", unit.optJSONObject("tools") ?: JSONObject())
      .put("moduleNames", unit.optJSONObject("modules")?.names() ?: org.json.JSONArray())
    if (full) for (field in listOf("modules", "inputs", "background"))
      destination.put(field, unit.optJSONObject(field) ?: JSONObject())
  }
}
