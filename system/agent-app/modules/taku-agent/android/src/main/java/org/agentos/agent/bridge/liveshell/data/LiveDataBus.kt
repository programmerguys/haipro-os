package org.agentos.agent.bridge.liveshell.data

import java.security.MessageDigest
import org.json.JSONArray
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
 * Broker topics reserve capacity; a newer local value may override ordinary keys. Managed morphs and
 * scene-owned values stay together, including at the 64-topic limit. Live Lab previews are process-local.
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
  private var demo: Map<String, Entry> = emptyMap()
  private var managed: Set<String> = emptySet()
  private var viewSeq = 0L

  /** Offers the broker's file text; true when it changed the view (a larger `seq`, or a new `boot`). */
  @Synchronized
  fun offerBroker(text: String?): Boolean {
    val doc = parseObject(text) ?: return false
    if (doc.optString("schema") != SCHEMA) return false
    val seq = doc.optLong("seq", -1)
    val boot = doc.optString("boot")
    if (seq < 0 || (boot == brokerBoot && seq <= brokerSeq)) return false
    val raw = doc.optJSONObject("topics") ?: return false
    val next = entries(raw, "broker").toMutableMap()
    if (!validScene(doc)) {
      // An older broker publishes its two writes separately. Never suppress unrelated topics.
      // A bad *versioned* transaction is refused as a whole, retaining the last complete view.
      if (doc.optJSONObject("morph") != null || hasSceneIdentity(raw)) return false
      next.remove(SCENE)
      next.remove(CONTEXT)
    } else if (raw.has(SCENE)) {
      val scene = next[SCENE] ?: return false
      val context = next[CONTEXT] ?: return false
      val start = minOf(scene.at, context.at)
      next[SCENE] = scene.copy(at = start)
      next[CONTEXT] = context.copy(at = start)
      demo = emptyMap()
    }
    managed = next.keys.filterTo(mutableSetOf()) { it.startsWith("morph.") || raw.optJSONObject(it)?.has("sceneId") == true }
    broker = next
    viewSeq++
    brokerSeq = seq
    brokerBoot = boot
    return true
  }

  /** Restores the app's own topics (local.json) once at start. */
  @Synchronized
  fun restoreLocal(text: String?) {
    val doc = parseObject(text) ?: return
    local.clear()
    local.putAll(entries(doc.optJSONObject("topics"), "app").filterKeys { !it.startsWith("morph.") })
    viewSeq++
  }

  /**
   * An in-app write. [valueJson] is any JSON value (an object, a number, a string…); null or `"null"` clears the
   * topic. Returns null on success, else the refusal code.
   */
  @Synchronized
  fun set(topic: String, valueJson: String?, ttlMs: Long = 0): String? {
    if (!TOPIC.matches(topic)) return "BAD_TOPIC"
    if (topic.startsWith("morph.")) return "SCENE_TOPIC_MANAGED"
    val now = clock()
    if (valueJson == null || valueJson.trim() == "null") { local.remove(topic); viewSeq++; return null }
    if (topic in managed && broker[topic]?.live(now) == true) return "SCENE_TOPIC_MANAGED"
    if (valueJson.length > MAX_VALUE_CHARS) return "VALUE_TOO_LARGE"
    val value = try { JSONTokener(valueJson).nextValue() } catch (_: JSONException) { return "BAD_VALUE" }
    if (value == null || value == JSONObject.NULL) { local.remove(topic); viewSeq++; return null }
    local.entries.removeAll { !it.value.live(now) }
    if (topic !in local && local.size >= MAX_TOPICS) return "TOO_MANY_TOPICS"
    val visible = merged(now)
    if (topic !in visible && visible.size >= MAX_TOPICS) return "TOO_MANY_TOPICS"
    local[topic] = Entry(value, now, ttlMs.coerceIn(0, MAX_TTL_MS), "app")
    viewSeq++
    return null
  }

  /** Keep the preview together. Ordinary set() can never impersonate a broker scene. */
  @Synchronized
  fun preview(values: Map<String, JSONObject>, ttlMs: Long): String? {
    val now = clock()
    if (values.isEmpty()) {
      demo = emptyMap()
      viewSeq++
      return null
    }
    if (SCENE !in values || CONTEXT !in values || values.keys.any { !TOPIC.matches(it) }) return "BAD_TOPIC"
    if (values.values.any { it.toString().length > MAX_VALUE_CHARS }) return "VALUE_TOO_LARGE"
    if (values.keys.any { broker[it]?.live(now) == true || local[it]?.live(now) == true }) return "TOPIC_IN_USE"
    if (merged(now, includeDemo = false).size + values.size > MAX_TOPICS) return "TOO_MANY_TOPICS"
    demo = values.mapValues { Entry(it.value, now, ttlMs.coerceIn(1, MAX_TTL_MS), "livelab") }
    viewSeq++
    return null
  }

  private fun merged(now: Long, includeDemo: Boolean = true): Map<String, Entry> {
    val out = LinkedHashMap<String, Entry>()
    for ((name, entry) in broker) if (entry.live(now)) out[name] = entry
    for ((name, entry) in local.toSortedMap()) {
      if (!entry.live(now)) continue
      val other = out[name]
      if (other == null) {
        if (out.size < MAX_TOPICS) out[name] = entry
      } else if (name !in managed && other.at <= entry.at) out[name] = entry
    }
    if (includeDemo && demo.isNotEmpty() && out.size + demo.size <= MAX_TOPICS &&
      demo.all { it.value.live(now) && it.key !in out }) out.putAll(demo)
    return out
  }

  /** The merge order and capacity are resolved before serialization to any bridge. */
  @Synchronized
  fun snapshot(): JSONObject {
    val now = clock()
    val topics = JSONObject()
    for ((name, entry) in merged(now)) topics.put(name, entry.toJson())
    return JSONObject().put("schema", SCHEMA).put("at", now).put("viewSeq", viewSeq).put("topics", topics)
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
    private fun hasSceneIdentity(raw: JSONObject): Boolean {
      val a = raw.optJSONObject(SCENE)
      return listOf(a, a?.optJSONObject("value"), raw.optJSONObject(CONTEXT)).any {
        it != null && (it.has("sceneId") || it.has("generation"))
      }
    }

    /** Legacy digest used before ownership tags. Sort JSON keys at every depth as the broker did. */
    private fun canonical(v: Any): String = when (v) {
      is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(v.get(it)) }
      is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.get(it)) }
      else -> JSONArray().put(v).toString().let { it.substring(1, it.length - 1) }
    }

    internal fun validScene(doc: JSONObject): Boolean {
      val topics = doc.optJSONObject("topics") ?: return false
      val stamp = doc.optJSONObject("morph")
      if (!topics.has(SCENE) && !topics.has(CONTEXT)) return stamp == null || stamp.optString("op") == "clear"
      val a = topics.optJSONObject(SCENE) ?: return false
      val b = topics.optJSONObject(CONTEXT) ?: return false
      val scene = a.optJSONObject("value") ?: return false
      val context = b.optJSONObject("value") ?: return false
      if (a.optLong("ttlMs") != b.optLong("ttlMs")) return false
      if (stamp == null) {
        if (hasSceneIdentity(topics)) return false
        val original = scene.optString("scene") + "\n" + scene.optString("title") + "\n" + canonical(context)
        val hashed = MessageDigest.getInstance("SHA-256").digest(original.toByteArray(Charsets.UTF_8))
        val fingerprint = hashed.take(8).joinToString("") { "%02x".format(it.toInt() and 255) }
        return fingerprint == scene.optString("hash")
      }
      val id = stamp.optString("sceneId")
      val generation = stamp.optLong("generation")
      val op = if (scene.optBoolean("islandRequested", true)) "show" else "clear"
      return id.isNotEmpty() && generation > 0L && a.optLong("at") == b.optLong("at") && op == stamp.optString("op") &&
        listOf(scene, a, b).all { it.optString("sceneId") == id && it.optLong("generation") == generation }
    }

    const val SCENE = "morph.scene"
    const val CONTEXT = "morph.context"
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
