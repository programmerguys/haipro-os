// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import org.json.JSONArray
import org.json.JSONObject

/** The broker owns the catalog and paths. The hint is advisory, never selects or installs a skill. */
internal class SkillHint(
  private val connected: () -> Boolean = { true },
  private val register: (lost: () -> Unit) -> (() -> Unit),
) : RequestBinding {
  override val name = TARGET
  override val listening get() = connected()
  override fun listen(changed: () -> Unit) = register(changed)
  override fun capture() = request(JSONObject().put("prompt", "").put("skills", JSONArray()).put("builtin", JSONObject.NULL))

  override fun request(facts: JSONObject): InputFrame {
    val prompt = facts.opt("prompt")
    val skills = facts.optJSONArray("skills")
    require(facts.length() == 3 && prompt is String && prompt.length <= 4096 &&
      Charsets.UTF_8.newEncoder().canEncode(prompt) && prompt.toByteArray().size <= 4096 &&
      skills != null && skills.length() <= 128 && facts.has("builtin")) { "INVALID_ARGUMENTS" }
    val seen = mutableSetOf<String>()
    for (i in 0 until skills.length()) {
      val skill = skills.opt(i)
      require(skill is String && NAME.matches(skill) && seen.add(skill)) { "INVALID_ARGUMENTS" }
    }
    val builtin = facts.opt("builtin")
    require(builtin === JSONObject.NULL || (builtin is String && builtin in seen)) { "INVALID_ARGUMENTS" }
    return InputFrame(0L, JSONObject().put("prompt", prompt).put("skills", JSONArray(seen)).put("builtin", builtin))
  }

  override fun validate(frame: InputFrame, output: JSONObject): JSONObject {
    val chosen = output.opt("skill")
    val skills = frame.facts.getJSONArray("skills")
    require(output.length() == 1 && (chosen === JSONObject.NULL ||
      (chosen is String && (0 until skills.length()).any { skills.getString(it) == chosen }))) { "INVALID_SKILL" }
    return JSONObject().put("skill", chosen)
  }

  companion object {
    const val TARGET = "agy.skillHint"
    private val NAME = Regex("[a-z0-9][a-z0-9-]{0,63}")
  }
}
