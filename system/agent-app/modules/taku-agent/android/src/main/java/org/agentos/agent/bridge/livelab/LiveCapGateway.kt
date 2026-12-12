package org.agentos.agent.bridge.livelab

import android.content.Context
import android.net.Uri
import org.json.JSONObject

/** Uses the same signed UI gateway as the JS application. Never writes a local fallback. */
internal object LiveCapGateway {
  private const val AUTHORITY = "org.agentos.assistant.agent-gateway"
  fun call(context: Context, operation: String, args: JSONObject = JSONObject()): JSONObject {
    val resolver = context.contentResolver
    val input = JSONObject().put("operation", operation).put("args", args)
    val result = resolver.call(Uri.parse("content://$AUTHORITY"), "livecap", input.toString(), null)
      ?.getString("result") ?: error("GATEWAY_UNAVAILABLE")
    var envelope = JSONObject(result)
    if (envelope.has("resultUri")) {
      val uri = Uri.parse(envelope.getString("resultUri"))
      check(uri.scheme == "content" && uri.authority == AUTHORITY && uri.path?.startsWith("/result/") == true)
      val bytes = resolver.openInputStream(uri)?.use { it.readNBytes(2_097_153) } ?: error("RESULT_EXPIRED")
      check(bytes.size <= 2_097_152) { "RESPONSE_TOO_LARGE" }
      envelope = JSONObject(String(bytes, Charsets.UTF_8))
    }
    if (!envelope.optBoolean("ok")) error(envelope.optString("code", "GATEWAY_ERROR"))
    val body = envelope.getJSONObject("result")
    if (!body.optBoolean("ok")) error(body.optString("code", "INVALID_RESPONSE"))
    return body
  }
}
