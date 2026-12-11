package org.agentos.agent.bridge.liveshell.data

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * The live data bus (`haipro.live-data/1`): small, fast-changing values (a flight's gate, a countdown target, focus
 * state, the next meeting, the weather) that any live surface reads by topic. It is the data half of the Living OS:
 * an Agent writes a surface's code once (`liveui/…`) and then only moves its numbers here, with no compile and no
 * hot patch.
 *
 * Two writers, one view:
 * - the broker (`haipro` op `livedata/…`, LiveDataActions.java) replaces `files/live_data/bus.json` by rename;
 * - the app itself ([set] from JS or a native producer), kept in `files/live_data/local.json`.
 *
 * A local value wins over the broker's for the same topic only when it was written later. Pure (no Android type),
 * so the JVM tests drive it.
 */
class LiveDataBus(private val clock: () -> Long = System::currentTimeMillis) {
  data class Entry(val value: Any, val at: Long, val ttlMs: Long, val source: String) {
    fun live(now: Long): Boolean = ttlMs <= 0 || now < at + ttlMs
    fun toJson(): JSONObject = JSONObject().put("value", value).put("at", at).put("ttlMs", ttlMs).put("source", source)
  }

  private var broker: Map<String, Entry> = emptyMap()
  private var brokerSeq = -1L
  private var brokerBoot = ""
  private val local = LinkedHashMap<String, Entry>()

  /** Offers the broker's file text; true when it changed the view (a larger `seq`, or a new `boot`). */
  @Synchronized
  fun offerBroker(text: String?): Boolean {
    val doc = parseObject(text) ?: return false
    if (doc.optString("schema") != SCHEMA) return false
    val seq = doc.optLong("seq", -1)
    val boot = doc.optString("boot")
    if (seq < 0 || (boot == brokerBoot && seq <= brokerSeq)) return false
    broker = entries(doc.optJSONObject("topics"), "broker")
    brokerSeq = seq
    brokerBoot = boot
    return true
  }

  /** Restores the app's own topics (local.json) once at start. */
  @Synchronized
  fun restoreLocal(text: String?) {
    val doc = parseObject(text) ?: return
    local.clear()
    local.putAll(entries(doc.optJSONObject("topics"), "app"))
  }

  /**
   * An in-app write. [valueJson] is any JSON value (an object, a number, a string…); null or `"null"` clears the
   * topic. Returns null on success, else the refusal code.
   */
  @Synchronized
  fun set(topic: String, valueJson: String?, ttlMs: Long = 0): String? {
    if (!TOPIC.matches(topic)) return "BAD_TOPIC"
    if (valueJson == null || valueJson.trim() == "null") { local.remove(topic); return null }
    if (valueJson.length > MAX_VALUE_CHARS) return "VALUE_TOO_LARGE"
    val value = try { JSONTokener(valueJson).nextValue() } catch (_: JSONException) { return "BAD_VALUE" }
    if (value == null || value == JSONObject.NULL) { local.remove(topic); return null }
    if (!local.containsKey(topic) && local.size >= MAX_TOPICS) return "TOO_MANY_TOPICS"
    local[topic] = Entry(value, clock(), ttlMs.coerceIn(0, MAX_TTL_MS), "app")
    return null
  }

  /** The merged, unexpired view: `{schema, at, topics: {name: {value, at, ttlMs, source}}}`. */
  @Synchronized
  fun snapshot(): JSONObject {
    val now = clock()
    val merged = LinkedHashMap<String, Entry>()
    for ((name, entry) in broker) if (entry.live(now)) merged[name] = entry
    for ((name, entry) in local) if (entry.live(now) && (merged[name]?.at ?: Long.MIN_VALUE) <= entry.at) merged[name] = entry
    val topics = JSONObject()
    for ((name, entry) in merged) topics.put(name, entry.toJson())
    return JSONObject().put("schema", SCHEMA).put("at", now).put("topics", topics)
  }

  /** The app's own topics, for local.json. */
  @Synchronized
  fun localJson(): String {
    val topics = JSONObject()
    for ((name, entry) in local) topics.put(name, entry.toJson())
    return JSONObject().put("schema", SCHEMA).put("topics", topics).toString()
  }

  private fun entries(raw: JSONObject?, source: String): Map<String, Entry> {
    if (raw == null) return emptyMap()
    val out = LinkedHashMap<String, Entry>()
    for (name in raw.keys()) {
      if (out.size >= MAX_TOPICS) break
      if (!TOPIC.matches(name)) continue
      val item = raw.optJSONObject(name) ?: continue
      val value = item.opt("value") ?: continue
      if (value == JSONObject.NULL || value.toString().length > MAX_VALUE_CHARS) continue
      out[name] = Entry(value, item.optLong("at"), item.optLong("ttlMs").coerceIn(0, MAX_TTL_MS), item.optString("source", source).take(32))
    }
    return out
  }

  private fun parseObject(text: String?): JSONObject? =
    if (text.isNullOrBlank()) null else try { JSONObject(text) } catch (_: JSONException) { null }

  companion object {
    const val SCHEMA = "haipro.live-data/1"
    const val DIRECTORY = "live_data"
    const val BROKER_FILE = "bus.json"
    const val LOCAL_FILE = "local.json"
    /** Mirrors LiveDataActions.java and src/liveshell/liveDataStore.ts. */
    val TOPIC = Regex("[a-z][a-z0-9_.-]{0,63}")
    const val MAX_TOPICS = 64
    const val MAX_VALUE_CHARS = 8 * 1024
    const val MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000
  }
}
