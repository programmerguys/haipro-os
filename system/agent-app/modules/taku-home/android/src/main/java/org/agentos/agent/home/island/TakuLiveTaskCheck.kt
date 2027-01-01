package org.agentos.agent.home.island

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.TakuLiveTask
import org.agentos.agent.home.assistant.TakuLiveTasks
import org.agentos.agent.live.skydive.TaskRoute
import org.json.JSONObject

/**
 * Draws a task that does not exist, to look at the island. For adb only, see `HomeAssistantProvider`:
 * `content call --uri content://org.agentos.agent.home-assistant --method assistant/taku-live-island-check --arg
 * '{"id":"a","worker":"codex","state":"running","request":"…"}'`, with `runId`, `where`, `step` and `result` as a real task has
 * them. The same `id` goes on with the same task. It sends nothing to any worker and writes nothing down. With the `runId` of a
 * real run, a tap opens its page.
 *
 * [SEND] is the opposite: `{"task":"codex: …"}` is really handed over, as `@taku task` in a voice session would, to check the
 * way to the worker and back without one. What the model would hear goes to logcat, without the texts.
 */
internal object TakuLiveTaskCheck {
  const val METHOD = "assistant/taku-live-island-check"
  const val SEND = "assistant/taku-live-task-send"
  private const val PREFIX = "check-"
  private val started = HashMap<String, Long>()

  fun call(context: Context, args: JSONObject): JSONObject {
    val id = PREFIX + args.optString("id", "1").take(40)
    fun text(name: String) = args.optString(name).takeIf { it.isNotBlank() }?.take(4_000)
    val task = try {
      TakuLiveTask(
        id, TakuLiveTask.Worker.valueOf(args.optString("worker", "codex").uppercase()), text("request") ?: "Check",
        TakuLiveTask.State.valueOf(args.optString("state", "running").uppercase()), started.getOrPut(id) { System.currentTimeMillis() },
        runId = text("runId"), where = text("where"), step = text("step"), result = text("result"),
      )
    } catch (_: IllegalArgumentException) {
      throw AssistantException("INVALID_ARGUMENT", "worker: codex, taku, screen. state: sending, running, needs_user, done, failed, stopped")
    }
    // After the answer: only the caller is waiting for this method, and drawing is none of its time.
    Handler(Looper.getMainLooper()).post { TakuLiveTaskIsland.of(context).show(task) }
    return JSONObject().put("check", true).put("id", id).put("worker", task.worker.name).put("state", task.state.name)
  }

  fun send(context: Context, args: JSONObject): JSONObject {
    val (route, text) = TaskRoute.of(args.optString("task"))
    lateinit var session: TakuLiveTasks
    session = TakuLiveTasks(context) { update ->
      Log.i("TakuLiveTasks", "$route said ${update.text.length} characters, final=${update.final}")
      if (update.final) session.close()
    }
    session.send(text, route)?.let { throw AssistantException("INVALID_ARGUMENT", it) }
    return JSONObject().put("route", route.name)
  }
}
