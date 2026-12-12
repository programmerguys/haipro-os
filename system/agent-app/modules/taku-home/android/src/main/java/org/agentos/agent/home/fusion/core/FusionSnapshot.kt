// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * `haipro.fusion-feed/1` as Home reads it (spec/fusion/feed.schema.json, contract §1.3). [parse] checks every
 * field it reads the same way as the schema and as `src/fusion/feed.ts` `parseSnapshot`: a known field that does not
 * fit makes the whole snapshot null, never a half-read snapshot and never an exception. Keys it does not know are
 * ignored, at every level: the broker, this APK and the JS overlay are hot-pushed separately, and a newer writer's
 * extra field must not blank the notch line on an older reader. The schema's `additionalProperties: false` binds
 * the writer (its fixtures), not this reader. Sections Home does not draw yet are kept as raw JSON.
 */
data class FusionSnapshot(
  val seq: Long,
  val at: Long,
  val boot: String,
  /** Null when the broker has no task section (no FM-1 group); an empty list means no tasks. */
  val tasks: List<Task>?,
  val counts: Counts?,
  val budget: Budget?,
  val sidekey: SideKey?,
  /** `field`, `fleet`, `saved` as delivered (JSONObject or null), for the parts that own them. */
  val raw: Map<String, Any?>,
) {
  enum class State { Running, Needs, Done, Failed, Stopped }

  data class Origin(val node: String, val nodeLabel: String, val agent: String)
  data class Progress(val done: Int, val total: Int)
  data class Option(val id: String, val label: String, val primary: Boolean)
  data class Needs(val askId: String, val text: String, val options: List<Option>, val answerable: Boolean)

  /** A lease applies only to one exact run. Invalid optional metadata must fall back to normal delivery. */
  data class GroupDisposition(val groupId: String, val taskId: String, val threadId: String, val turnId: String,
                              val generation: Long, val expiresAtMs: Long) {
    fun receipt(): JSONObject = JSONObject().put("groupId", groupId).put("taskId", taskId).put("threadId", threadId)
      .put("turnId", turnId).put("generation", generation).put("expiresAtMs", expiresAtMs)
  }

  data class Task(
    val id: String,
    val source: String,
    val state: State,
    val title: String,
    val origin: Origin,
    val threadId: String?,
    val startedAt: Long,
    val updatedAt: Long,
    val progress: Progress?,
    val needs: Needs?,
    val resultText: String?,
    val ack: Boolean,
    val tracked: Boolean,
    val hidden: Boolean,
    val turnId: String? = null,
    val groupDisposition: GroupDisposition? = null,
  ) {
    fun group(nowWall: Long): GroupDisposition? = groupDisposition?.takeIf {
      it.taskId == id && it.threadId == threadId && it.turnId == turnId && it.generation > 0 && it.expiresAtMs > nowWall
    }
  }

  data class Counts(val running: Int, val needs: Int, val done: Int)
  data class Budget(val hourLimit: Int, val hourUsed: Int, val dayGrown: Int, val daySilenced: Int)
  data class SideKey(val down: Boolean, val downAt: Long, val upAt: Long, val edge: Long)

  companion object {
    const val SCHEMA = "haipro.fusion-feed/1"
    /** What Home holds before any snapshot arrived: seq -1, so the first real one (seq ≥ 0) always wins. */
    val EMPTY = FusionSnapshot(-1, 0, "", null, null, null, null, emptyMap())

    private val SOURCES = setOf("task", "delegate", "event", "workspace", "probe")
    private val STATES = mapOf("running" to State.Running, "needs" to State.Needs, "done" to State.Done,
      "failed" to State.Failed, "stopped" to State.Stopped)
    private val TASK_KEYS = setOf("id", "source", "state", "title", "origin", "threadId", "startedAt", "updatedAt", "progress",
      "needs", "result", "ack", "tracked", "hidden")

    /** The snapshot in [text], or null when it is not a valid `haipro.fusion-feed/1`. */
    fun parse(text: String?): FusionSnapshot? = try {
      if (text == null || text.length > MAX_CHARS) null else parse(JSONObject(text))
    } catch (_: Exception) {
      null
    }

    /** At most 256 KiB of JSON: the broker caps tasks at 64. */
    const val MAX_CHARS = 256 * 1024

    fun parse(json: JSONObject): FusionSnapshot? = try { strict(json) } catch (_: Invalid) { null } catch (_: org.json.JSONException) { null }

    private class Invalid : Exception()

    private fun strict(o: JSONObject): FusionSnapshot {
      need(o.opt("schema") == SCHEMA)
      val seq = whole(o.opt("seq"))
      val at = whole(o.opt("at"))
      val boot = text(o.opt("boot"), 64)
      need(boot.isNotEmpty())
      val tasks = if (o.has("tasks")) {
        val array = o.opt("tasks") as? JSONArray ?: throw Invalid()
        need(array.length() <= 64)
        (0 until array.length()).map { task(array.opt(it) as? JSONObject ?: throw Invalid()) }
      } else null
      val counts = (o.opt("counts") as? JSONObject)?.let {
        exact(it, "running", "needs", "done")
        Counts(count(it.opt("running")), count(it.opt("needs")), count(it.opt("done")))
      } ?: run { need(!o.has("counts")); null }
      val budget = (o.opt("budget") as? JSONObject)?.let {
        exact(it, "hourLimit", "hourUsed", "dayGrown", "daySilenced")
        Budget(count(it.opt("hourLimit")), count(it.opt("hourUsed")), count(it.opt("dayGrown")), count(it.opt("daySilenced")))
      } ?: run { need(!o.has("budget")); null }
      val sidekey = when (val s = o.opt("sidekey")) {
        null, JSONObject.NULL -> null
        is JSONObject -> {
          exact(s, "down", "downAt", "upAt", "edge")
          SideKey(s.opt("down") as? Boolean ?: throw Invalid(), whole(s.opt("downAt")), whole(s.opt("upAt")), whole(s.opt("edge")))
        }
        else -> throw Invalid()
      }
      val raw = LinkedHashMap<String, Any?>()
      for (key in listOf("field", "fleet", "saved")) if (o.has(key)) {
        val value = o.opt(key)
        need(value == JSONObject.NULL || value is JSONObject)
        raw[key] = if (value == JSONObject.NULL) null else value
      }
      return FusionSnapshot(seq, at, boot, tasks, counts, budget, sidekey, raw)
    }

    private fun task(t: JSONObject): Task {
      need(TASK_KEYS.all { t.has(it) })
      val source = text(t.opt("source"), 16)
      need(source in SOURCES)
      val state = STATES[t.opt("state")] ?: throw Invalid()
      val origin = t.opt("origin") as? JSONObject ?: throw Invalid()
      exact(origin, "node", "nodeLabel", "agent")
      val progress = when (val p = t.opt("progress")) {
        JSONObject.NULL -> null
        is JSONObject -> { exact(p, "done", "total"); Progress(count(p.opt("done")), count(p.opt("total")).also { need(it >= 1) }) }
        else -> throw Invalid()
      }
      val needs = when (val n = t.opt("needs")) {
        JSONObject.NULL -> null
        is JSONObject -> {
          exact(n, "askId", "text", "options", "answerable")
          val options = n.opt("options") as? JSONArray ?: throw Invalid()
          need(options.length() <= 8)
          Needs(text(n.opt("askId"), 128).also { need(it.isNotEmpty()) }, text(n.opt("text"), 600),
            (0 until options.length()).map { i ->
              val option = options.opt(i) as? JSONObject ?: throw Invalid()
              val primary = if (option.has("primary")) option.opt("primary") as? Boolean ?: throw Invalid() else false
              Option(text(option.opt("id"), 64).also { need(it.isNotEmpty()) }, text(option.opt("label"), 80), primary)
            }, n.opt("answerable") as? Boolean ?: throw Invalid())
        }
        else -> throw Invalid()
      }
      val result = when (val r = t.opt("result")) {
        JSONObject.NULL -> null
        is JSONObject -> { exact(r, "text"); text(r.opt("text"), 4800) }
        else -> throw Invalid()
      }
      val thread = when (val id = t.opt("threadId")) { JSONObject.NULL -> null; else -> text(id, 128) }
      return Task(text(t.opt("id"), 128).also { need(it.isNotEmpty()) }, source, state, text(t.opt("title"), 240),
        Origin(text(origin.opt("node"), 128), text(origin.opt("nodeLabel"), 128), text(origin.opt("agent"), 64)),
        thread, whole(t.opt("startedAt")), whole(t.opt("updatedAt")), progress, needs, result,
        bool(t.opt("ack")), bool(t.opt("tracked")), bool(t.opt("hidden")),
        (t.opt("turnId") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }, disposition(t.optJSONObject("groupDisposition")))
    }

    private fun disposition(o: JSONObject?): GroupDisposition? {
      if (o == null || o.opt("deferDone") != true) return null
      return try {
        fun key(name: String) = text(o.opt(name), 128).also { need(it.isNotBlank()) }
        GroupDisposition(key("groupId"), key("taskId"), key("threadId"), key("turnId"),
          whole(o.opt("generation")), whole(o.opt("expiresAtMs")))
      } catch (_: Invalid) { null }
    }

    private fun need(condition: Boolean) { if (!condition) throw Invalid() }
    /** Every one of [keys] is present; other keys are a newer writer's and are ignored. */
    private fun exact(o: JSONObject, vararg keys: String) { need(keys.all { o.has(it) }) }
    private fun whole(v: Any?): Long = when (v) {
      is Int -> v.toLong().also { need(it >= 0) }
      is Long -> v.also { need(it >= 0) }
      else -> throw Invalid()
    }
    private fun count(v: Any?): Int = whole(v).also { need(it <= Int.MAX_VALUE) }.toInt()
    private fun bool(v: Any?): Boolean = v as? Boolean ?: throw Invalid()
    private fun text(v: Any?, max: Int): String = (v as? String ?: throw Invalid()).also { need(it.length <= max) }
  }
}
