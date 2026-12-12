package org.agentos.agent.bridge.livemorph

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `taku.island.v2` activity a Proactive scene shows on SystemUI's own camera-cutout island (`livemorph/trigger`
 * with `island: true`, broker LiveMorphActions → [LiveMorphReceiver]). Pure: no Android type, so the JVM tests check
 * every scene against the protocol's limits (spec/taku-island-v2.schema.json).
 *
 * Only public templates (`highlight`, `basic`) and fields any publisher may use; every string is clipped to the
 * schema's limit, every colour and time checked, so nothing an agent puts in a scene's context can make SystemUI
 * reject the activity. One activity (tag [TAG], id [ID]) per phone: a new scene replaces the old one in place.
 *
 * The scene's context is the agent's: `flight` reads `code`, `from`, `to`, `gate`, `seat`, `boardsAt` (epoch ms);
 * `focus` reads `minutes`, `endsAt` (epoch ms), `task`; `morning` / `evening` / `custom` read `line` (one line of body).
 */
object LiveMorphIslandPayloads {
  const val TAG = "livemorph:island"
  const val ID = 2911
  const val CHANNEL = "livemorph_island"

  const val PIC_PLANE = "morph_plane"
  const val PIC_FOCUS = "morph_focus"
  const val PIC_SCENE = "morph_scene"
  const val ACT_OPEN = "open_home"

  val SCENES = listOf("flight", "focus", "morning", "evening", "custom")

  /** Parsed and bounded scene: what every other function here reads. */
  data class Morph(val scene: String, val title: String, val hash: String, val at: Long, val until: Long, val context: JSONObject)

  /** Null when the broadcast's JSON is not a scene this island shows (unknown scene, not an object, too large). */
  fun parse(json: String?, now: Long): Morph? {
    if (json == null || json.length > MAX_JSON_CHARS) return null
    val doc = runCatching { JSONObject(json) }.getOrNull() ?: return null
    val scene = doc.optString("scene")
    if (scene !in SCENES) return null
    val until = doc.optLong("until", now + DEFAULT_TIMEOUT_S * 1000L)
    if (until <= now) return null
    return Morph(
      scene = scene,
      title = clip(doc.optString("title").trim().ifEmpty { defaultTitle(scene) }, 80),
      hash = doc.optString("hash").filter { it.isLetterOrDigit() }.take(16),
      at = doc.optLong("at", now),
      until = until,
      context = doc.optJSONObject("context") ?: JSONObject(),
    )
  }

  fun defaultTitle(scene: String): String = when (scene) {
    "flight" -> "航班出发"
    "focus" -> "专注模式"
    "morning" -> "早安"
    "evening" -> "晚间"
    else -> "当前场景"
  }

  fun pics(morph: Morph): List<String> = listOf(pic(morph.scene))

  fun actions(@Suppress("UNUSED_PARAMETER") morph: Morph): List<String> = listOf(ACT_OPEN)

  fun label(action: String): String = if (action == ACT_OPEN) "打开桌面" else action

  fun title(morph: Morph, now: Long): String = expanded(morph, now).getString("title")

  fun text(morph: Morph, now: Long): String = expanded(morph, now).optString("body")

  fun payload(morph: Morph, now: Long, alert: Boolean = true): JSONObject = JSONObject()
    .put("version", 2)
    .put("compact", compact(morph, now))
    .put("expanded", expanded(morph, now))
    .put("tap", "expand")
    .put("cardPosition", "below")
    .put("alert", alert)
    .put("timeoutS", ((morph.until - now) / 1000L).coerceIn(60L, MAX_TIMEOUT_S))
    .put("staleAfterS", 900)

  private fun pic(scene: String): String = when (scene) {
    "flight" -> PIC_PLANE
    "focus" -> PIC_FOCUS
    else -> PIC_SCENE
  }

  /** A future epoch-ms time from the context, or null. */
  private fun future(context: JSONObject, key: String, now: Long): Long? =
    context.optLong(key, 0L).takeIf { it > now && it - now < MAX_TIMEOUT_S * 1000L }

  private fun focusEnd(morph: Morph, now: Long): Long? = future(morph.context, "endsAt", now)
    ?: morph.context.optInt("minutes", 0).takeIf { it in 1..720 }?.let { morph.at + it * 60_000L }?.takeIf { it > now }

  private fun compact(morph: Morph, now: Long): JSONObject {
    val icon = JSONObject().put("type", "icon").put("pic", pic(morph.scene)).put("tint", true)
    val trailing = when (morph.scene) {
      "flight" -> future(morph.context, "boardsAt", now)?.let { JSONObject().put("type", "countdown").put("endEpochMs", it) }
        ?: textSlot(morph.context.optString("gate").ifEmpty { morph.context.optString("code") }.ifEmpty { "航班" })
      "focus" -> focusEnd(morph, now)?.let { JSONObject().put("type", "countdown").put("endEpochMs", it) } ?: textSlot("专注中")
      else -> textSlot(morph.title)
    }
    return JSONObject().put("a", icon).put("b", trailing)
  }

  private fun textSlot(text: String) = JSONObject().put("type", "text").put("text", clip(text, 16)).put("emphasis", "accent")

  private fun expanded(morph: Morph, now: Long): JSONObject {
    val c = morph.context
    val base = JSONObject()
      .put("title", morph.title)
      .put("actions", JSONArray(listOf(ACT_OPEN)))
      .put("tapAction", ACT_OPEN)
    return when (morph.scene) {
      "flight" -> {
        val route = listOf(c.optString("from"), c.optString("to")).filter { it.isNotBlank() }.joinToString(" → ")
        val gate = c.optString("gate").ifBlank { "—" }
        val parts = listOfNotNull(
          c.optString("code").takeIf { it.isNotBlank() }?.let { if (route.isEmpty()) it else "$it $route" } ?: route.ifEmpty { null },
          "登机口 $gate",
          c.optString("seat").takeIf { it.isNotBlank() }?.let { "座位 $it" },
          if (future(c, "boardsAt", now) != null) "倒计时到登机" else null,
        )
        base.put("template", "highlight").put("body", clip(parts.joinToString(" · "), 2000))
          .put("highlight", JSONObject().put("text", clip(gate, 12)).put("label", "登机口")).put("accentColor", "#9CC8FF")
      }
      "focus" -> {
        val minutes = c.optInt("minutes", 0).takeIf { it in 1..720 }
        val task = c.optString("task").takeIf { it.isNotBlank() }
        val body = listOfNotNull(minutes?.let { "$it 分钟深度专注" }, task, "通知已收敛，结束后一键清场").joinToString(" · ")
        base.put("template", "basic").put("body", clip(body, 2000)).put("accentColor", "#8BF0BA")
      }
      else -> base.put("template", "basic")
        .put("body", clip(c.optString("line").ifBlank { "Living OS 已切到「${morph.title}」场景，左右滑动桌面查看活体副屏。" }, 2000))
        .put("accentColor", if (morph.scene == "evening") "#C9A7FF" else "#FFC46B")
    }
  }

  fun clip(text: String, max: Int): String =
    if (text.codePointCount(0, text.length) <= max) text else text.substring(0, text.offsetByCodePoints(0, max))

  const val MAX_JSON_CHARS = 8 * 1024
  const val DEFAULT_TIMEOUT_S = 3_600L
  const val MAX_TIMEOUT_S = 43_200L
}
