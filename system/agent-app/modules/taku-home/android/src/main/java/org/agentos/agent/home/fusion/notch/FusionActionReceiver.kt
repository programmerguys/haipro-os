// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.agentos.agent.home.fusion.core.FusionHost
import org.json.JSONObject

/**
 * The needs card's buttons (not exported; FM-1). Each button is its own PendingIntent (task, ask and option in its
 * data), so a press reaches the controller as that exact answer. One ask is answered once, in two layers:
 *
 * - here: the asks already pressed are kept on disk (device-protected prefs, the newest [KEEP]), so a press the
 *   system replays — after this list's process died, or long after — is dropped before it reaches the broker;
 * - in the broker, the authority: `fusion/task/answer` checks the live ask (task, askId, option offered, answerable)
 *   and claims it in its ledger before the source acts, so any repeat is `FUSION_ASK_CLOSED`, across restarts too.
 */
class FusionActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != ANSWER) return
    val task = intent.getStringExtra(EXTRA_TASK).orEmpty()
    val ask = intent.getStringExtra(EXTRA_ASK).orEmpty()
    val option = intent.getStringExtra(EXTRA_OPTION).orEmpty()
    if (task.isEmpty() || ask.isEmpty() || option.isEmpty()) return
    if (!first(context, "$task\u001f$ask")) return
    val controller = NotchPart.controller
    if (controller != null) { controller.answer(task, ask, option); return }
    // No notch in this process (it failed to install): the broker still takes the answer.
    val pending = goAsync()
    Thread({
      try { FusionHost.call("task/answer", JSONObject().put("taskId", task).put("askId", ask).put("optionId", option)) }
      catch (failed: Exception) { Log.w("FusionNotch", "answer not delivered: ${failed.message}") }
      finally { pending.finish() }
    }, "fusion-answer").start()
  }

  companion object {
    const val ANSWER = "org.agentos.agent.fusion.ANSWER"
    const val EXTRA_TASK = "taskId"
    const val EXTRA_ASK = "askId"
    const val EXTRA_OPTION = "optionId"
    const val KEEP = 64
    private const val PREFS = "fusion_answers"
    private const val SEEN = "seen"
    private const val SEP = '\u001e'

    /** True the first time [key] is pressed on this device (the newest [KEEP] are remembered across restarts). */
    @Synchronized internal fun first(context: Context, key: String): Boolean {
      val prefs = runCatching {
        context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      }.getOrNull()
      if (prefs == null) {
        // No storage (very early boot): this process's memory still drops repeats.
        val (fresh, next) = remember(memory, key)
        memory = next
        return fresh
      }
      val (fresh, next) = remember(prefs.getString(SEEN, "").orEmpty(), key)
      // commit, not apply: the next press may come from a new process right after this one dies.
      if (fresh) prefs.edit().putString(SEEN, next).commit()
      return fresh
    }

    private var memory = ""

    /** Pure: whether [key] is new in [stored] (entries split by U+001E), and the list with it added, newest [KEEP]. */
    internal fun remember(stored: String, key: String): Pair<Boolean, String> {
      val seen = if (stored.isEmpty()) ArrayList() else stored.split(SEP).toMutableList()
      if (key in seen) return false to stored
      seen += key
      while (seen.size > KEEP) seen.removeAt(0)
      return true to seen.joinToString(SEP.toString())
    }
  }
}
