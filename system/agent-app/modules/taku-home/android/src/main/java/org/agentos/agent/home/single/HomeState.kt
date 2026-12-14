package org.agentos.agent.home.single

import org.json.JSONArray
import org.json.JSONObject

/** Persistent references only. Feed, applications and region programs retain their own data. */
internal data class HomeState(
  val revision: Long = 0,
  val single: Boolean = true,
  val lake: Boolean = true,
  val suggestions: Boolean = true,
  val focus: String? = null,
  val shortcuts: List<String> = emptyList(),
  val recent: List<String> = emptyList(),
  val saved: List<String> = emptyList(),
  val suppressed: List<String> = emptyList(),
  val completed: List<String> = emptyList(),
  val affinity: Map<String, Int> = emptyMap(),
  val recentTools: List<String> = emptyList(),
) {
  fun shortcut(key: String, pin: Boolean): HomeState {
    require(key.isNotBlank()) { "NO_APP" }
    if (pin == (key in shortcuts)) return this
    require(!pin || shortcuts.size < 4) { "SHORTCUT_LIMIT" }
    return copy(shortcuts = if (pin) shortcuts + key else shortcuts - key)
  }

  fun opened(key: String) = copy(recent = promote(recent, key).take(8))

  // Learn from deliberate, local choices only. A generated program cannot report its own use.
  fun feedback(id: String, delta: Int): HomeState {
    if (!suggestions || !id.startsWith("region:cap.")) return this
    val strength = ((affinity[id] ?: 0) + delta).coerceIn(-8, 8)
    return copy(affinity = if (strength == 0) affinity - id else affinity + (id to strength))
  }

  fun choose(id: String) = copy(focus = id, suppressed = suppressed - id, completed = completed - id,
    recentTools = if (id.startsWith("region:cap.")) promote(recentTools, id).take(64) else recentTools)
  fun dismiss(id: String) = copy(focus = focus?.takeUnless { it == id }, suppressed = promote(suppressed, id))
  fun finish(id: String) = dismiss(id).copy(completed = promote(completed, id))
  fun keep(id: String, value: Boolean) = copy(saved = if (value) promote(saved, id) else saved - id)

  fun json() = JSONObject()
    .put("revision", revision).put("mode", if (single) "single" else "classic")
    .put("wallpaper", if (lake) "lake" else "original").put("suggestions", suggestions)
    .put("focus", focus ?: JSONObject.NULL).put("affinity", JSONObject(affinity))
    .put("recentTools", JSONArray(recentTools))
    .put("shortcuts", JSONArray(shortcuts)).put("recent", JSONArray(recent))
    .put("saved", JSONArray(saved)).put("suppressed", JSONArray(suppressed)).put("completed", JSONArray(completed))

  companion object {
    // Only launch recents are a bounded cache. Saved and completed references are user decisions.
    private fun promote(values: List<String>, id: String) = listOf(id) + (values - id)
    fun decode(data: JSONObject): HomeState {
      fun list(name: String): List<String> {
        val src = data.optJSONArray(name) ?: return emptyList()
        return (0 until src.length()).mapNotNull { i -> (src.opt(i) as? String)?.takeIf { it.isNotBlank() } }
          .distinct()
      }
      return HomeState(data.optLong("revision", 0), data.optString("mode") != "classic",
        data.optString("wallpaper") != "original", data.optBoolean("suggestions", true),
        data.opt("focus") as? String, list("shortcuts").take(4), list("recent").take(8),
        list("saved"), list("suppressed"), list("completed"),
        data.optJSONObject("affinity")?.let { values ->
          values.keys().asSequence().filter { it.startsWith("region:cap.") }
            .associateWith { values.optInt(it, 0).coerceIn(-8, 8) }
        }.orEmpty(), list("recentTools").take(64))
    }
  }
}

/** A deliberate selection always wins. An incoming candidate may not displace a current one. */
internal fun selectFocus(s: HomeState, eligible: List<String>, present: Set<String>, retained: String?): String? {
  s.focus?.takeIf { it in present }?.let { return it }
  if (!s.suggestions) return null
  fun allowed(id: String) = id in present && id in eligible && id !in s.suppressed && id !in s.completed
  return retained?.takeIf(::allowed) ?: eligible.firstOrNull(::allowed)
}
