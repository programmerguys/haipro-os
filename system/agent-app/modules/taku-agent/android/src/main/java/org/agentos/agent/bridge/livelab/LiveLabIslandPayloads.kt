package org.agentos.agent.bridge.livelab

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `taku.island.v2` payloads Live Lab posts to SystemUI's own camera-cutout island (system/island,
 * docs/dynamic-island-developer.md). Pure: no Android type, so the JVM tests check every scene against the protocol's
 * limits.
 *
 * Only public templates (`progress`, `highlight`, `basic`) and fields any publisher may use: an unknown field, a
 * reserved template (`assistant`) or an `ai-*` animation would make SystemUI reject the whole activity, and Live Lab
 * exists to show the island the way every app sees it.
 *
 * One activity (tag [TAG], id [ID]) moves through the scenes: SystemUI keeps it as the same activity across updates,
 * so a later `alert: true` after an update with `alert: false` is an accepted false → true flip (the 30 s per
 * notification cooldown still applies; [LiveLabActivity] also asks SystemUI to expand the card explicitly).
 */
object LiveLabIslandPayloads {
  const val TAG = "livelab:island"
  const val ID = 2899
  const val CHANNEL = "livelab_island"

  /** Picture keys (`taku.island.pics`). */
  const val PIC_TASK = "lab_task"
  const val PIC_PLANE = "lab_plane"
  const val PIC_DONE = "lab_done"

  /** Action keys (`taku.island.actions`): each needs a Notification.Action with this app's PendingIntent. */
  const val ACT_OPEN = "open_lab"
  const val ACT_DONE = "done"
  const val ACT_STOP = "stop"

  const val TASK_STEPS = 4
  val GATES = listOf("B12", "C7", "D31")

  enum class Scene { TASK, FLIGHT, ALERT, DONE }

  /** What the island shows now; [LiveLabActivity] keeps one and moves it with every button. */
  data class State(
    val scene: Scene,
    val progress: Double = 0.25,
    val startedAt: Long,
    val boardsAt: Long,
    val gate: String = GATES[0],
  ) {
    /** "更新状态 / 进度": the task advances a step (wrapping to the first), the flight changes gate. */
    fun advanced(): State = when (scene) {
      Scene.TASK, Scene.ALERT -> copy(scene = Scene.TASK, progress = if (progress >= 1.0) 0.25 else (progress + 0.25).coerceAtMost(1.0))
      Scene.FLIGHT -> copy(gate = GATES[(GATES.indexOf(gate) + 1).mod(GATES.size)])
      Scene.DONE -> copy(scene = Scene.TASK, progress = 0.25)
    }

    val step: Int get() = (progress * TASK_STEPS).toInt().coerceIn(1, TASK_STEPS)
  }

  fun initial(scene: Scene, now: Long): State = State(scene = scene, startedAt = now, boardsAt = now + 42 * 60_000L)

  /** The picture keys [payload] references for [scene] (all must be in the pics Bundle). */
  fun pics(scene: Scene): List<String> = when (scene) {
    Scene.TASK, Scene.ALERT -> listOf(PIC_TASK)
    Scene.FLIGHT -> listOf(PIC_PLANE)
    Scene.DONE -> listOf(PIC_DONE)
  }

  /** The action keys [payload] references for [scene] (all must be in the actions Bundle). */
  fun actions(scene: Scene): List<String> = when (scene) {
    Scene.TASK -> listOf(ACT_DONE, ACT_STOP, ACT_OPEN)
    Scene.FLIGHT -> listOf(ACT_OPEN)
    Scene.ALERT -> listOf(ACT_DONE, ACT_STOP, ACT_OPEN)
    Scene.DONE -> listOf(ACT_OPEN)
  }

  /** Button label of each action key, for the notification's own buttons. */
  fun label(action: String): String = when (action) {
    ACT_DONE -> "完成"
    ACT_STOP -> "停止"
    else -> "打开 Live Lab"
  }

  /** Plain notification title/text (the ordinary notification stays useful on its own). */
  fun title(state: State): String = expanded(state).getString("title")

  fun text(state: State): String = expanded(state).optString("body")

  fun payload(state: State, alert: Boolean): JSONObject = JSONObject()
    .put("version", 2)
    .put("compact", compact(state))
    .put("expanded", expanded(state))
    .put("tap", "expand")
    .put("cardPosition", "below")
    .put("alert", alert)
    .put("timeoutS", when (state.scene) { Scene.FLIGHT -> 7_200; Scene.DONE -> 600; else -> 1_800 })
    .put("staleAfterS", 900)

  private fun compact(state: State): JSONObject = when (state.scene) {
    Scene.TASK -> JSONObject()
      .put("a", JSONObject().put("type", "icon").put("pic", PIC_TASK).put("tint", true).put("progress", state.progress))
      .put("b", JSONObject().put("type", "timer").put("startEpochMs", state.startedAt))
    Scene.FLIGHT -> JSONObject()
      .put("a", JSONObject().put("type", "icon").put("pic", PIC_PLANE).put("tint", true))
      .put("b", JSONObject().put("type", "countdown").put("endEpochMs", state.boardsAt))
    Scene.ALERT -> JSONObject()
      .put("a", JSONObject().put("type", "icon").put("pic", PIC_TASK).put("tint", true))
      .put("b", JSONObject().put("type", "text").put("text", "需要你").put("emphasis", "accent"))
    Scene.DONE -> JSONObject()
      .put("a", JSONObject().put("type", "icon").put("pic", PIC_DONE).put("tint", true))
      .put("b", JSONObject().put("type", "text").put("text", "完成").put("emphasis", "accent"))
  }

  private fun expanded(state: State): JSONObject = when (state.scene) {
    Scene.TASK -> JSONObject()
      .put("template", "progress")
      .put("title", "Live Lab · 任务进行中")
      .put("body", "第 ${state.step} / $TASK_STEPS 步：编译 → 签名 → 热切 → 验收")
      .put("progress", JSONObject().put("value", state.progress))
      .put("actions", JSONArray(listOf(ACT_DONE, ACT_STOP)))
      .put("primaryAction", ACT_DONE)
      .put("tapAction", ACT_OPEN)
      .put("accentColor", "#8BF0BA")
    Scene.FLIGHT -> JSONObject()
      .put("template", "highlight")
      .put("title", "NH968 东京 → 上海")
      .put("body", "登机口 ${state.gate} · 座位 32A · 倒计时到登机")
      .put("highlight", JSONObject().put("text", state.gate).put("label", "登机口"))
      .put("actions", JSONArray(listOf(ACT_OPEN)))
      .put("tapAction", ACT_OPEN)
      .put("accentColor", "#9CC8FF")
    Scene.ALERT -> JSONObject()
      .put("template", "basic")
      .put("title", "Live Lab · 需要你确认")
      .put("body", "第 ${state.step} 步等待验收：点「完成」通过，或「停止」结束这次测试。")
      .put("actions", JSONArray(listOf(ACT_DONE, ACT_STOP)))
      .put("primaryAction", ACT_DONE)
      .put("tapAction", ACT_OPEN)
      .put("accentColor", "#FFC46B")
    Scene.DONE -> JSONObject()
      .put("template", "basic")
      .put("title", "Live Lab · 已完成")
      .put("body", "全部 $TASK_STEPS 步通过。10 分钟后自动消失，或在 Live Lab 里「清除」。")
      .put("actions", JSONArray(listOf(ACT_OPEN)))
      .put("tapAction", ACT_OPEN)
      .put("accentColor", "#8BF0BA")
  }
}
