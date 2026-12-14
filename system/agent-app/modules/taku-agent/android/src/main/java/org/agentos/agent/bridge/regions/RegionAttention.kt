package org.agentos.agent.bridge.regions

import android.content.Context
import org.json.JSONObject

/** Only the declared, bounded eligibility window persists. No event body or user text is copied. */
data class RegionAttention(val priority: Int, val until: Long) {
  internal fun encode(revision: String) = JSONObject().put("revision", revision)
    .put("priority", priority).put("until", until).toString()

  companion object {
    fun parse(value: JSONObject?, now: Long): RegionAttention? {
      val p = value?.optInt("priority", 0) ?: return null
      val end = value.optLong("until", 0L)
      if (p !in 1..100 || end <= now || end > now + 86_400_000) return null
      return RegionAttention(p, end)
    }

    private fun store(c: Context) = c.getSharedPreferences("liveos.eligible.v1", Context.MODE_PRIVATE)

    fun load(c: Context, entries: List<RegionSummary>): Map<String, RegionAttention> {
      val prefs = store(c)
      val now = System.currentTimeMillis()
      return buildMap {
        for (entry in entries) {
          if (!entry.installed || !RegionIdentity.personal(entry.target)) continue
          val raw = prefs.getString(entry.target, null) ?: continue
          val item = runCatching { JSONObject(raw) }.getOrNull() ?: continue
          if (item.optString("revision") == entry.revision) parse(item, now)?.let { put(entry.target, it) }
        }
      }
    }

    internal fun publish(c: Context, name: String, revision: String, request: RegionAttention?): Boolean {
      if (!RegionIdentity.personal(name)) return false
      val encoded = request?.encode(revision)
      val prefs = store(c)
      if (prefs.getString(name, null) == encoded) return false
      prefs.edit().putString(name, encoded).apply()
      return true
    }
  }
}
