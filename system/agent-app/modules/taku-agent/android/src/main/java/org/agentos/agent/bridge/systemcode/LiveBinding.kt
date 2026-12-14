// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONArray
import org.json.JSONObject

/** The host grants inputs and checks effects. Scripts cannot invent a subscriber or credentials. */
internal class LiveBinding(override val name: String) : RequestBinding {
  override val listening = true
  override fun listen(changed: () -> Unit): () -> Unit = {}
  override fun capture() = request(when (name) {
    CONTEXT -> JSONObject().put("prompt", "").put("style", "concise")
    ROUTER -> JSONObject().put("event", "service.start").put("sender", "service.start").put("targets", JSONArray())
    else -> JSONObject().put("kind", "describe")
  })

  override fun request(facts: JSONObject): InputFrame {
    when (name) {
      CONTEXT -> {
        val prompt = facts.opt("prompt")
        require(facts.length() == 2 && prompt is String && prompt.length <= 4096 &&
          Charsets.UTF_8.newEncoder().canEncode(prompt) && prompt.toByteArray().size <= 4096 &&
          style(facts.opt("style"))) { "INVALID_CONTEXT" }
      }
      ROUTER -> {
        require(facts.length() == 3 && service(facts.opt("event")) && service(facts.opt("sender"))) { "INVALID_ROUTE" }
        names(facts, "targets", true)
      }
      else -> {
        require(service(name)) { "INVALID_SERVICE" }
        when (facts.opt("kind")) {
          "describe" -> require(facts.length() == 1) { "INVALID_DESCRIPTION" }
          "command", "event" -> require(facts.length() == 4 && facts.opt("state") is JSONObject &&
            facts.has("data") && symbol(facts.opt("name"), facts.opt("kind") == "event")) { "INVALID_INPUT" }
          else -> error("INVALID_INPUT")
        }
      }
    }
    return InputFrame(0, facts)
  }

  override fun validate(frame: InputFrame, output: JSONObject): JSONObject {
    require(output.toString().toByteArray().size <= 8192) { "OUTPUT_LIMIT" }
    when (name) {
      CONTEXT -> require(output.length() == 1 && style(output.opt("style"))) { "INVALID_STYLE" }
      ROUTER -> {
        val accepted = names(frame.facts, "targets", true)
        require(output.length() == 1 && accepted.containsAll(names(output, "targets", true))) { "INVALID_ROUTE" }
      }
      else -> if (frame.facts.opt("kind") == "describe") {
        val commands = names(output, "commands", false)
        val events = names(output, "events", true)
        require(output.length() == 2 && (commands.isNotEmpty() || events.isNotEmpty())) { "INVALID_DESCRIPTION" }
      } else {
        require(output.keys().asSequence().all { it in setOf("state", "view", "emit") } &&
          output.opt("state") is JSONObject && (!output.has("view") || output.opt("view") is String)) { "INVALID_RESULT" }
        if (output.has("emit")) {
          val event = output.optJSONObject("emit")
          require(event != null && event.length() == 2 && service(event.opt("name")) && event.has("data")) { "INVALID_EVENT" }
        }
      }
    }
    return output
  }

  companion object {
    const val CONTEXT = "agy.context"
    const val ROUTER = "runtime.dispatch"
    const val LIMIT = 24
    private val SERVICE = Regex("service[.][a-z][A-Za-z0-9_.-]{0,47}")
    private val COMMAND = Regex("[a-z][A-Za-z0-9_.-]{0,47}")
    fun service(value: Any?) = value is String && SERVICE.matches(value)
    fun handles(value: String) = value == CONTEXT || value == ROUTER || service(value)
    private fun style(v: Any?) = v == "concise" || v == "detailed"
    private fun symbol(v: Any?, event: Boolean) = if (event) service(v) else v is String && COMMAND.matches(v)
    fun names(body: JSONObject, key: String, events: Boolean): List<String> {
      val values = body.optJSONArray(key) ?: error("INVALID_NAMES")
      require(values.length() <= LIMIT) { "TOO_MANY_NAMES" }
      val set = linkedSetOf<String>()
      for (i in 0 until values.length()) {
        val v = values.opt(i)
        require(v is String && symbol(v, events) && set.add(v)) { "INVALID_NAMES" }
      }
      return set.toList()
    }
  }
}
