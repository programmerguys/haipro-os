package org.agentos.agent.bridge.livelab

import org.agentos.agent.bridge.livemorph.LiveMorphIslandPayloads
import org.json.JSONArray
import org.json.JSONObject

/**
 * Live Lab's one-tap Proactive demos (section ⑤): the two scenes, as the `livemorph/trigger` arguments an agent would
 * send, the scene's own live data, and what to clear afterwards. Pure: no Android type, so the JVM tests pin them.
 *
 * Each demo first pushes its scene data to the app's live data bus (`trip.flight`, `focus.session`: what a live
 * subpage reads), then asks the broker for `livemorph/trigger` through Taku's open-access provider. Where the broker
 * refuses an app caller (forwarded Living-OS families answer only root, system, shell and trusted platform
 * components: `TRUSTED_CALLER_ONLY`), Live Lab plays the same scene on the phone alone: `morph.*` on the app's bus
 * ([localTopics]) and the island posted in-process ([morph]), and says which path it took.
 */
object LiveLabMorph {
  const val TOPIC_FLIGHT = "trip.flight"
  const val TOPIC_FOCUS = "focus.session"
  const val TOPIC_SCENE = "morph.scene"
  const val TOPIC_CONTEXT = "morph.context"
  const val ORIGIN = "livelab"
  const val FLIGHT_TTL_MS = 2 * 60 * 60_000L
  const val FOCUS_MINUTES = 25

  /** Topics "结束场景并一键清场" clears (app bus) and asks the broker to clear. */
  val CLEAR_TOPICS = listOf(TOPIC_SCENE, TOPIC_CONTEXT, TOPIC_FLIGHT, TOPIC_FOCUS)

  data class Demo(val name: String, val trigger: JSONObject, val dataTopic: String, val data: JSONObject, val ttlMs: Long)

  fun flight(now: Long): Demo {
    val boardsAt = now + 42 * 60_000L
    val data = JSONObject().put("code", "NH968").put("from", "HND 东京羽田").put("to", "PVG 上海浦东").put("gate", "112").put("seat", "32A")
      .put("boardsAt", boardsAt).put("status", "on_time")
    return Demo("东京 NH968 出发", trigger("flight", "东京 NH968 出发", JSONObject(data.toString()), FLIGHT_TTL_MS), TOPIC_FLIGHT, data, FLIGHT_TTL_MS)
  }

  fun focus(now: Long): Demo {
    val ttl = FOCUS_MINUTES * 60_000L
    val data = JSONObject().put("minutes", FOCUS_MINUTES).put("startedAt", now).put("endsAt", now + ttl).put("task", "Living OS 演示")
    return Demo("25 分钟深度专注", trigger("focus", "25 分钟深度专注", JSONObject(data.toString()), ttl), TOPIC_FOCUS, data, ttl)
  }

  private fun trigger(scene: String, title: String, context: JSONObject, ttl: Long): JSONObject = JSONObject()
    .put("scene", scene).put("title", title).put("context", context).put("island", true).put("wakeAgent", false)
    .put("ttlMs", ttl).put("origin", ORIGIN)

  fun clearArgs(): JSONObject = JSONObject().put("topics", JSONArray(listOf(TOPIC_FLIGHT, TOPIC_FOCUS)))

  /** The scene as [LiveMorphIslandPayloads] reads it, for the in-process island. */
  fun morph(demo: Demo, now: Long): LiveMorphIslandPayloads.Morph? {
    val t = demo.trigger
    val doc = JSONObject().put("scene", t.getString("scene")).put("title", t.getString("title")).put("hash", "livelab")
      .put("at", now).put("until", now + demo.ttlMs).put("context", t.getJSONObject("context"))
    return LiveMorphIslandPayloads.parse(doc.toString(), now)
  }

  /** `morph.scene` / `morph.context` as the broker writes them, for the phone-only path. */
  fun localTopics(demo: Demo, now: Long): Map<String, JSONObject> {
    val t = demo.trigger
    return linkedMapOf(
      TOPIC_SCENE to JSONObject().put("scene", t.getString("scene")).put("title", t.getString("title")).put("hash", "livelab")
        .put("at", now).put("until", now + demo.ttlMs).put("origin", ORIGIN),
      TOPIC_CONTEXT to t.getJSONObject("context"),
    )
  }

  /**
   * One line for the log from the open-access envelope of a broker call: `null` when the broker did it, else why not
   * (`TRUSTED_CALLER_ONLY`, `LIVE_FAMILY_UNAVAILABLE`, `no_provider`, …).
   */
  fun refusal(envelope: JSONObject): String? {
    if (!envelope.optBoolean("ok")) {
      val code = envelope.optString("code").ifEmpty { envelope.optString("error") }.ifEmpty { "refused" }
      val reason = envelope.optString("reason")
      return if (reason.isNotEmpty() && reason != code) "$code/$reason" else code
    }
    val answer = envelope.optJSONObject("result") ?: return null
    return if (answer.has("ok") && !answer.optBoolean("ok")) answer.optString("code").ifEmpty { "refused" } else null
  }

  /** "当前活跃场景" from the merged live data view (`{topics:{name:{value, source}}}`). */
  fun describeScene(snapshot: JSONObject?, now: Long): String {
    val entry = snapshot?.optJSONObject("topics")?.optJSONObject(TOPIC_SCENE) ?: return "当前活跃场景：无"
    val value = entry.optJSONObject("value") ?: return "当前活跃场景：无"
    val until = value.optLong("until", 0L)
    val left = if (until > now) " · 剩 ${(until - now + 59_999) / 60_000} 分钟" else ""
    return "当前活跃场景：${value.optString("scene")} · ${value.optString("title")}$left（来源 ${entry.optString("source").ifEmpty { "?" }}）"
  }
}
