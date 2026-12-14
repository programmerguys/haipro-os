// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONArray
import org.json.JSONObject

/** One synchronous command tree, with read-your-writes. Only the caller commits the completed tree. */
internal class LiveBatch(
  private val directory: Map<String, JSONObject>,
  private val read: (String) -> JSONObject,
  private val invoke: (String, JSONObject) -> JSONObject,
  private val dispatch: ((JSONObject) -> JSONObject)?,
  private val checkLive: () -> Unit,
) {
  private val pending = linkedMapOf<String, JSONObject>()
  private val steps = JSONArray()
  private val routes = JSONArray()

  fun execute(target: String, name: String, data: Any, commit: (Map<String, JSONObject>) -> Unit): JSONObject {
    deliver(target, "command", name, data, 0)
    val result = JSONObject().put("steps", steps).put("routes", routes)
    check(result.toString().toByteArray().size <= 49152) { "CHAIN_OUTPUT_LIMIT" }
    checkLive()
    commit(pending)
    return result
  }

  private fun deliver(target: String, kind: String, name: String, data: Any, depth: Int) {
    checkLive()
    check(depth <= 5 && steps.length() < 12) { "CHAIN_LIMIT" }
    val contract = directory[target] ?: error("NO_SERVICE")
    require(name in LiveBinding.names(contract, kind + "s", kind == "event")) { "UNKNOWN_COMMAND" }
    val facts = JSONObject().put("kind", kind).put("name", name).put("data", data)
      .put("state", pending[target] ?: read(target))
    val receipt = invoke(target, facts)
    check(receipt.getString("revision") == contract.getString("revision")) { "STALE_REVISION" }
    val output = receipt.getJSONObject("output")
    pending[target] = output.getJSONObject("state")
    steps.put(receipt.put("target", target).put("name", name))
    val event = output.optJSONObject("emit") ?: return
    val channel = event.getString("name")
    val eligible = directory.filterValues { channel in LiveBinding.names(it, "events", true) }.keys.sorted()
    val request = JSONObject().put("event", channel).put("sender", target).put("targets", JSONArray(eligible))
    checkLive()
    val route = dispatch?.invoke(request)
    val chosen = route?.let { LiveBinding.names(it.getJSONObject("output"), "targets", true) } ?: eligible
    require(eligible.containsAll(chosen)) { "INVALID_ROUTE" }
    routes.put(request.put("selected", JSONArray(chosen)).put("revision", route?.getString("revision") ?: "builtin"))
    for (next in chosen) deliver(next, "event", channel, event.get("data"), depth + 1)
  }
}
