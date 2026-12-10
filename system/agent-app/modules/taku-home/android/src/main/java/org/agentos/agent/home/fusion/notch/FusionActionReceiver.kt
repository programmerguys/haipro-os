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
 * data), so a press reaches the controller as that exact answer. A press replayed by the system answers nothing new:
 * the controller's card has moved on, and the broker answers an ask once (`FUSION_ASK_CLOSED`); this receiver also
 * drops a repeat of the last presses it has seen.
 */
class FusionActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != ANSWER) return
    val task = intent.getStringExtra(EXTRA_TASK).orEmpty()
    val ask = intent.getStringExtra(EXTRA_ASK).orEmpty()
    val option = intent.getStringExtra(EXTRA_OPTION).orEmpty()
    if (task.isEmpty() || ask.isEmpty() || option.isEmpty()) return
    if (!first("$task\n$ask")) return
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
    private val seen = LinkedHashSet<String>()

    /** True the first time [key] is pressed (the newest 64 are remembered). */
    @Synchronized internal fun first(key: String): Boolean {
      if (!seen.add(key)) return false
      while (seen.size > 64) seen.remove(seen.first())
      return true
    }
  }
}
