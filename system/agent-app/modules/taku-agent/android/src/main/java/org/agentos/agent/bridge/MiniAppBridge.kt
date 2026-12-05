package org.agentos.agent.bridge

import org.json.JSONObject

/**
 * The native side of the HaiPro mini-app sandbox protocol (the page side is `BRIDGE_SHIM` in
 * `src/panels/miniApps.ts`). A page sends `{id, method, key?, value?, prefix?}`; the host answers with
 * `{id, ok, result}` or `{id, ok:false, code}`.
 *
 * This is the security boundary of the bridge: whatever the page sends, the only gateway call it can
 * become is one `miniapps` storage operation on the slug the host opened. Unknown fields (a `slug`, an
 * `operation`, an `action`) are refused rather than ignored, so a page can never address another app.
 */
object MiniAppBridge {
  private val SLUG = Regex("[a-z][a-z0-9-]{1,27}")
  private val KEY = Regex("[A-Za-z0-9_.:-]{1,128}")
  private val PREFIX = Regex("[A-Za-z0-9_.:-]{0,128}")
  private val FIELDS = mapOf("get" to setOf("key"), "set" to setOf("key", "value"), "delete" to setOf("key"), "list" to setOf("prefix"))
  const val MAX_MESSAGE = 300_000
  const val MAX_HTML_CHARS = 600_000

  class Refused(val code: String) : Exception(code)

  fun isSlug(value: String): Boolean = SLUG.matches(value) && !value.endsWith("-") && !value.contains("--")

  /** The request id, or 0 when the message has none (the reply then cannot be routed and is dropped). */
  fun id(message: String): Long = try {
    val value = JSONObject(message).opt("id")
    if (value is Number && value.toDouble() == value.toLong().toDouble() && value.toLong() > 0) value.toLong() else 0
  } catch (_: Exception) { 0 }

  /** Validates one page message and returns the gateway params `{operation, args}` bound to [slug]. */
  fun request(slug: String, message: String): JSONObject {
    if (!isSlug(slug)) throw Refused("MINIAPP_SLUG_INVALID")
    if (message.length > MAX_MESSAGE) throw Refused("BRIDGE_REQUEST_TOO_LARGE")
    val input = try { JSONObject(message) } catch (_: Exception) { throw Refused("BRIDGE_REQUEST_INVALID") }
    if (id(message) <= 0) throw Refused("BRIDGE_REQUEST_INVALID")
    val method = input.opt("method") as? String ?: throw Refused("BRIDGE_METHOD_UNSUPPORTED")
    val allowed = FIELDS[method] ?: throw Refused("BRIDGE_METHOD_UNSUPPORTED")
    val keys = input.keys()
    while (keys.hasNext()) {
      val field = keys.next()
      if (field != "id" && field != "method" && field !in allowed) throw Refused("UNSUPPORTED_PARAMETER")
    }
    val args = JSONObject().put("slug", slug)
    if (method != "list") {
      val key = input.opt("key") as? String
      if (key == null || !KEY.matches(key)) throw Refused("MINIAPP_STORAGE_KEY_INVALID")
      args.put("key", key)
    }
    if (method == "set") args.put("value", input.opt("value") as? String ?: throw Refused("MINIAPP_STORAGE_VALUE_INVALID"))
    if (method == "list" && input.has("prefix")) {
      val prefix = input.opt("prefix") as? String
      if (prefix == null || !PREFIX.matches(prefix)) throw Refused("MINIAPP_STORAGE_KEY_INVALID")
      args.put("prefix", prefix)
    }
    return JSONObject().put("operation", "storage/$method").put("args", args)
  }

  /** The reply for the page from a gateway envelope `{ok, result}` / `{ok:false, code}`. */
  fun reply(id: Long, envelope: String): String {
    val parsed = try { JSONObject(envelope) } catch (_: Exception) { return failure(id, "GATEWAY_UNAVAILABLE") }
    if (!parsed.optBoolean("ok")) return failure(id, parsed.optString("code").takeIf { Regex("[A-Z][A-Z_]{2,80}").matches(it) } ?: "GATEWAY_UNAVAILABLE")
    return JSONObject().put("id", id).put("ok", true).put("result", parsed.optJSONObject("result") ?: JSONObject()).toString()
  }

  fun failure(id: Long, code: String): String = JSONObject().put("id", id).put("ok", false).put("code", code).toString()
}
