package org.agentos.agent.bridge.liveshell.data

import java.util.concurrent.CopyOnWriteArrayList
import org.agentos.agent.bridge.systemcode.PreparedProjection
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
 * By default the later writer wins (app on ties). A resolution can select between two live entries only.
 * The writers' maps stay authoritative, including across expiry, rollback and a program change.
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
  private val inputs = CopyOnWriteArrayList<() -> Unit>()
  private var epoch = 0L
  private var projection = 0L
  private var choices: Map<String, String> = emptyMap()
  private var programActive = false
  private var expiresAt: Long? = null
  @Volatile internal var onResolutionChanged: (() -> Unit)? = null
  @Volatile internal var onExpiryChanged: (() -> Unit)? = null

  /** Offers the broker's file text; true when it changed the view (a larger `seq`, or a new `boot`). */
  fun offerBroker(text: String?): Boolean {
    val doc = parseObject(text) ?: return false
    if (doc.optString("schema") != SCHEMA) return false
    val seq = doc.optLong("seq", -1)
    val boot = doc.optString("boot")
    val next = entries(doc.optJSONObject("topics"), "broker")
    val reschedule = synchronized(this) {
      if (seq < 0 || (boot == brokerBoot && seq <= brokerSeq)) return false
      val previous = broker
      val restarted = boot != brokerBoot
      broker = next
      brokerSeq = seq
      brokerBoot = boot
      revise { name, _, remote, now -> !restarted && unchanged(previous[name], remote, now) }
    }
    notifyInputs(reschedule)
    return true
  }

  /** Restores the app's own topics (local.json) once at start. */
  fun restoreLocal(text: String?) {
    val doc = parseObject(text) ?: return
    val restored = entries(doc.optJSONObject("topics"), "app")
    val reschedule = synchronized(this) {
      val previous = if (choices.isEmpty()) emptyMap() else local.toMap()
      local.clear()
      local.putAll(restored)
      revise { name, app, _, now -> unchanged(previous[name], app, now) }
    }
    notifyInputs(reschedule)
  }

  /**
   * An in-app write. [valueJson] is any JSON value (an object, a number, a string…); null or `"null"` clears the
   * topic. Returns null on success, else the refusal code.
   */
  fun set(topic: String, valueJson: String?, ttlMs: Long = 0): String? =
    write(topic, valueJson, ttlMs, false) {}

  /** Replaying a durable projection after process creation is not a new business fact.
   * Compare the local writer (never the merged winner) in the same section as the update. */
  internal fun mirror(topic: String, valueJson: String, onChange: () -> Unit): String? =
    write(topic, valueJson, 0, true, onChange)

  private fun write(topic: String, valueJson: String?, ttlMs: Long, replay: Boolean, onChange: () -> Unit): String? {
    if (!TOPIC.matches(topic)) return "BAD_TOPIC"
    val value = if (valueJson == null || valueJson.trim() == "null") null else {
      if (valueJson.length > MAX_VALUE_CHARS) return "VALUE_TOO_LARGE"
      try { JSONTokener(valueJson).nextValue() } catch (_: JSONException) { return "BAD_VALUE" }
    }
    val reschedule = synchronized(this) {
      val previous = local[topic]
      if (value == null || value == JSONObject.NULL) {
        if (local.remove(topic) == null) return null
      } else {
        if (replay && previous != null && previous.ttlMs == 0L && previous.source == "app" &&
          sameValue(previous.value, value)) return null
        if (!local.containsKey(topic) && local.size >= MAX_TOPICS) return "TOO_MANY_TOPICS"
        local[topic] = Entry(value, clock(), ttlMs.coerceIn(0, MAX_TTL_MS), "app")
      }
      revise { name, app, _, now -> name != topic || unchanged(previous, app, now) }
    }
    notifyInputs(reschedule)
    onChange()
    return null
  }

  // A heartbeat can refresh the timestamp without changing the fact. Keep the current writer only
  // while both versions are live. The next calculation always sees the new timestamp and deadline.
  private fun unchanged(before: Entry?, after: Entry, now: Long) =
    before != null && before.live(now) && before.source == after.source && before.ttlMs == after.ttlMs &&
      sameValue(before.value, after.value)

  // Android JSONObject/JSONArray use reference equality. Broker snapshots reparse every topic,
  // including unchanged objects, and object key order is not significant.
  private fun sameValue(a: Any?, b: Any?): Boolean = when {
    a === b -> true
    a is JSONObject && b is JSONObject ->
      a.length() == b.length() && a.keys().asSequence().all { b.has(it) && sameValue(a.opt(it), b.opt(it)) }
    a is JSONArray && b is JSONArray ->
      a.length() == b.length() && (0 until a.length()).all { sameValue(a.opt(it), b.opt(it)) }
    else -> a == b
  }

  /** Every write invalidates in-flight frames. Keep accepted decisions only for unchanged live pairs. */
  private inline fun revise(keep: (String, Entry, Entry, Long) -> Boolean): Boolean {
    epoch++
    if (!programActive) return false
    val now = clock()
    val retained = LinkedHashMap<String, String>()
    val priorDeadline = expiresAt
    expiresAt = forEachConflict(now) { name, app, remote ->
      val choice = choices[name]
      if (choice != null && keep(name, app, remote, now)) retained[name] = choice
    }
    choices = retained
    return priorDeadline != expiresAt
  }

  private inline fun forEachConflict(now: Long, visit: (String, Entry, Entry) -> Unit): Long? {
    var deadline: Long? = null
    for ((name, app) in local) {
      val remote = broker[name] ?: continue
      if (!app.live(now) || !remote.live(now)) continue
      visit(name, app, remote)
      if (app.ttlMs > 0) deadline = minOf(deadline ?: Long.MAX_VALUE, app.at + app.ttlMs)
      if (remote.ttlMs > 0) deadline = minOf(deadline ?: Long.MAX_VALUE, remote.at + remote.ttlMs)
    }
    return deadline
  }

  private fun notifyInputs(reschedule: Boolean = false) {
    if (reschedule) onExpiryChanged?.invoke()
    inputs.forEach { runCatching { it() } }
  }

  internal fun listenResolutionInputs(changed: () -> Unit): () -> Unit {
    inputs.add(changed)
    return { inputs.remove(changed) }
  }

  /** Capture ownership by map, never by the display-only, producer-supplied source label. */
  @Synchronized internal fun captureResolution(): Pair<Long, JSONObject> {
    fun Entry.metadata() = JSONObject().put("at", at).put("ttlMs", ttlMs)
    val conflicts = JSONObject()
    forEachConflict(clock()) { name, app, remote ->
      conflicts.put(name, JSONObject().put("app", app.metadata()).put("broker", remote.metadata()))
    }
    return epoch to conflicts
  }

  /** Only the host's nonblocking acceptance CAS runs in the final critical section. */
  internal fun publishResolution(
    generation: Long, conflicts: Set<String>, selected: Map<String, String>?, accept: () -> Boolean,
  ): Boolean = prepareResolution(generation, conflicts, selected)?.commit(accept) ?: false

  /** Prepare entirely against one immutable pair of writers. No input, output or timer changes yet. */
  internal fun prepareResolution(
    generation: Long, conflicts: Set<String>, selected: Map<String, String>?,
  ): PreparedProjection? {
    val next = selected.orEmpty().toMap()
    if (next.any { (topic, writer) -> topic !in conflicts || (writer != "app" && writer != "broker") }) return null
    return synchronized(this) {
      if (generation != epoch) return null
      val now = clock()
      var count = 0
      val deadline = forEachConflict(now) { name, _, _ ->
        if (name !in conflicts) return null
        count++
      }
      if (count != conflicts.size) return null
      // Even an empty answer may depend on the number of live conflicts.
      Resolution(generation, projection, now, deadline, next, selected != null, choices != next)
    }
  }

  private inner class Resolution(
    val generation: Long? = null,
    val priorProjection: Long = 0,
    val preparedAt: Long = 0,
    val deadline: Long? = null,
    val next: Map<String, String> = emptyMap(),
    val active: Boolean = false,
    val different: Boolean = false,
  ) : PreparedProjection {
    override val monitor: Any get() = this@LiveDataBus
    private val nextExpiry = if (active) deadline else null
    private var changed = false

    override fun validLocked(): Boolean {
      if (generation == null) return true
      if (generation != epoch || priorProjection != projection) return false
      // No writer changed. The conflict set can only change by expiry or a wall-clock rewind.
      val now = clock()
      return now >= preparedAt && (deadline == null || now < deadline)
    }

    override fun installLocked() {
      if (generation == null) {
        epoch++
        changed = choices.isNotEmpty() || expiresAt != null
      } else changed = different || expiresAt != nextExpiry
      projection++
      choices = next
      programActive = active
      expiresAt = nextExpiry
    }

    override fun notifyChanged() {
      if (changed) onResolutionChanged?.invoke()
    }
  }

  internal fun prepareResolutionReset(): PreparedProjection = Resolution()
  internal fun resetResolution() { prepareResolutionReset().commit { true } }

  @Synchronized internal fun expiryDelay(): Long? = expiresAt?.let { (it - clock()).coerceAtLeast(0L) }

  /** TTL expiry is a source change even when neither writer publishes a new document. */
  internal fun expireResolution(): Boolean {
    synchronized(this) {
      val deadline = expiresAt ?: return false
      if (clock() < deadline) return false
      revise { _, _, _, _ -> true }
    }
    onResolutionChanged?.invoke()
    notifyInputs()
    return true
  }

  /** Called under the owner lock by both consumer reads and decision receipts. */
  private fun merged(now: Long): Map<String, Entry> {
    val merged = LinkedHashMap<String, Entry>()
    for ((name, entry) in broker) if (entry.live(now)) merged[name] = entry
    for ((name, entry) in local) {
      if (!entry.live(now)) continue
      val remote = merged[name]
      val useApp = when {
        remote == null -> true
        choices[name] == "app" -> true
        choices[name] == "broker" -> false
        else -> remote.at <= entry.at
      }
      if (useApp) merged[name] = entry
    }
    return merged
  }

  /** Entry identity tells us the writer even when values, timestamps and source labels are identical. */
  @Synchronized internal fun effectiveResolution(generation: Long, conflicts: Set<String>): Map<String, String>? {
    if (generation != epoch) return null
    val now = clock()
    if (expiresAt?.let { now >= it } == true) return null
    val view = merged(now)
    val actual = LinkedHashMap<String, String>()
    for ((name, app) in local) {
      if (!app.live(now) || broker[name]?.live(now) != true) continue
      actual[name] = if (view[name] === app) "app" else "broker"
    }
    return actual.takeIf { it.keys == conflicts }
  }

  /** The merged, unexpired view: `{schema, at, topics: {name: {value, at, ttlMs, source}}}`. */
  @Synchronized
  fun snapshot(): JSONObject {
    val now = clock()
    val topics = JSONObject()
    for ((name, entry) in merged(now)) topics.put(name, entry.toJson())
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
