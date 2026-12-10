// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.island.SystemIslandBridge
import org.json.JSONObject

/**
 * The notch's island activities (contract §3.2): the needs-you card, the icon-only capsule of a lit line and the
 * reply card it opens. Notification id [ID] 2811 with tag `taku-fusion:<taskId>` on the `taku_island` channel
 * (IMPORTANCE_LOW, silent, never promoted), so it never touches the conversation island's 2801 / `taku-island:`
 * entries. Expand and collapse go to SystemUI with this activity's own token: the conversation island's saved token
 * is never consulted, so an empty one there can never make Fusion's card look like the conversation's.
 *
 * [watch] reads SystemUI's island state while Fusion has an activity (or a needs task may want one) and reports what
 * the reducer needs: our card expanded (a capsule tap), our card closed, another card open.
 */
internal class FusionIslandPublisher(private val context: Context) {
  /** SystemUI's view of the island as the notch needs it. */
  data class Observed(val ownExpanded: String?, val otherCardOpen: Boolean)

  private val manager = context.getSystemService(NotificationManager::class.java)
  private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
  private var watching: Job? = null
  private var expanding: Job? = null
  /** Posted task ids; read by [observe] on the IO thread. */
  private val posted: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
  @Volatile var observed = Observed(null, false)
    private set

  init {
    runCatching { manager.createNotificationChannel(NotificationChannel(CHANNEL, "Taku activities", NotificationManager.IMPORTANCE_LOW)) }
  }

  fun postNeeds(task: FusionSnapshot.Task, copy: FusionIslandPayloads.Copy) =
    post(task, FusionIslandPayloads.needs(task, copy), FusionIslandPayloads.labels(task, copy, "needs"), copy.needs)

  fun postReply(task: FusionSnapshot.Task, copy: FusionIslandPayloads.Copy, capsule: Boolean) =
    post(task, FusionIslandPayloads.reply(task, copy, capsule), FusionIslandPayloads.labels(task, copy, "reply"),
      if (task.state == FusionSnapshot.State.Failed) copy.failed else copy.done)

  /**
   * Lock screen (contract §3.2): the card can outlive the unlock it was posted under (a needs card lives an hour), so
   * the notification is private with a public version that says only the state word, and every answer button asks
   * for an unlock first. [stateWord]: "Needs you", "Done" or "Didn't finish".
   */
  private fun post(task: FusionSnapshot.Task, payload: JSONObject, labels: Map<String, String>, stateWord: String) {
    val icon = Icon.createWithResource(context, context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
    val actions = Bundle()
    val public = Notification.Builder(context, CHANNEL).setSmallIcon(icon).setContentTitle(stateWord)
      .setCategory(Notification.CATEGORY_STATUS).build()
    val notification = Notification.Builder(context, CHANNEL).setSmallIcon(icon)
      .setContentTitle(payload.getJSONObject("expanded").getString("title"))
      .setContentText(payload.getJSONObject("expanded").optString("body").take(200))
      .setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_STATUS)
      .setVisibility(Notification.VISIBILITY_PRIVATE)
      .setPublicVersion(public)
      .setContentIntent(open(task))
    for ((id, label) in labels) {
      val intent = if (id == FusionIslandPayloads.OPEN) open(task) else answer(task, id)
      // Answers (approve, reject, …) act for the user: never from a locked screen.
      val action = Notification.Action.Builder(null as Icon?, label, intent)
        .setAuthenticationRequired(id != FusionIslandPayloads.OPEN).build()
      actions.putParcelable(id, action)
      notification.addAction(action)
    }
    notification.addExtras(Bundle().apply {
      putString("taku.island.v2", payload.toString())
      putBundle("taku.island.pics", Bundle().apply { putParcelable("taku", icon) })
      putBundle("taku.island.actions", actions)
    })
    val tag = TAG + task.id
    runCatching { manager.notify(tag, ID, notification.build()); posted += task.id }
      .onFailure { Log.w(LOG, "Fusion island activity unavailable", it) }
  }

  /** Takes [taskId]'s activity away (a no-op when it is not posted). */
  fun cancel(taskId: String) {
    runCatching { manager.cancel(TAG + taskId, ID) }
    posted -= taskId
  }

  /** Every Fusion activity except [keep]'s (Home restarted: nothing of the old process may linger). */
  fun cancelAllExcept(keep: String?) {
    runCatching {
      manager.activeNotifications.filter { it.id == ID && it.tag?.startsWith(TAG) == true && it.tag != keep?.let { k -> TAG + k } }
        .forEach { manager.cancel(it.tag, ID) }
    }
    posted.retainAll(setOfNotNull(keep))
  }

  /** Asks SystemUI to expand [taskId]'s card, retrying briefly while the notification lands. */
  fun expand(taskId: String) {
    expanding?.cancel()
    expanding = io.launch {
      repeat(10) {
        val snapshot = read()
        val key = snapshot?.let { SystemIslandBridge.ownKey(context, it, FusionIslandPayloads.token(taskId)) }
        if (key != null && call("expand", key)) return@launch
        delay(150)
      }
    }
  }

  /** Collapses our card if it is the one expanded (never someone else's). */
  fun collapse(taskId: String) {
    io.launch {
      val snapshot = read() ?: return@launch
      val key = SystemIslandBridge.ownKey(context, snapshot, FusionIslandPayloads.token(taskId)) ?: return@launch
      if (snapshot.optJSONObject("presentation")?.optJSONObject("card")?.optString("key") == key) call("collapse", null)
    }
  }

  /**
   * Polls SystemUI every [periodMs] while [wanted] says so, calling [onChange] on the main thread when [observed]
   * changes. [ownTask] is the task whose activity the reducer shows now (null: none).
   */
  fun watch(periodMs: Long, wanted: () -> Boolean, ownTask: () -> String?, onChange: () -> Unit) {
    if (watching?.isActive == true) return
    watching = io.launch {
      while (isActive && withContext(Dispatchers.Main) { wanted() }) {
        val task = withContext(Dispatchers.Main) { ownTask() }
        val next = read()?.let { observe(it, task) } ?: Observed(null, false)
        if (next != observed) {
          observed = next
          withContext(Dispatchers.Main) { onChange() }
        }
        delay(periodMs)
      }
      if (observed != Observed(null, false)) {
        observed = Observed(null, false)
        withContext(Dispatchers.Main) { onChange() }
      }
    }
  }

  /** Which task's card is expanded (ours), and whether a card that is not ours is open. */
  private fun observe(snapshot: JSONObject, ownTask: String?): Observed {
    val card = snapshot.optJSONObject("presentation")?.optJSONObject("card")?.optString("key")?.takeIf { it.isNotEmpty() }
      ?: return Observed(null, false)
    val ours = ownTask?.let { SystemIslandBridge.ownKey(context, snapshot, FusionIslandPayloads.token(it)) }
    if (ours != null && card == ours) return Observed(ownTask, false)
    // Any other expanded card: another app's, a call, an alarm, or the conversation island's.
    val fusion = posted.any { SystemIslandBridge.ownKey(context, snapshot, FusionIslandPayloads.token(it)) == card }
    return Observed(null, !fusion)
  }

  private fun read(): JSONObject? = runCatching {
    context.contentResolver.call(SystemIslandBridge.URI, "state", null, null)?.getString("json")?.let(::JSONObject)?.takeIf { it.optBoolean("ok") }
  }.getOrNull()

  private fun call(method: String, key: String?): Boolean = runCatching {
    context.contentResolver.call(SystemIslandBridge.URI, method, key, null)?.getString("json")?.let { JSONObject(it).optBoolean("ok") } == true
  }.getOrDefault(false)

  /** Opens the task's conversation in TAKU (the main activity with its thread), or TAKU itself without one. */
  private fun open(task: FusionSnapshot.Task): PendingIntent =
    PendingIntent.getActivity(context, task.id.hashCode(), Intent().setClassName(context.packageName, "org.agentos.agent.MainActivity")
      .setData(Uri.Builder().scheme("taku-fusion").authority("open").appendPath(task.id).build())
      .putExtra("threadId", task.threadId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  /** A needs-card button: [FusionActionReceiver] with the task, ask and option (each its own PendingIntent). */
  private fun answer(task: FusionSnapshot.Task, optionId: String): PendingIntent {
    val askId = task.needs?.askId.orEmpty()
    val intent = Intent(context, FusionActionReceiver::class.java).setAction(FusionActionReceiver.ANSWER)
      .setData(Uri.Builder().scheme("taku-fusion").authority("answer").appendPath(task.id).appendPath(askId).appendPath(optionId).build())
      .putExtra(FusionActionReceiver.EXTRA_TASK, task.id).putExtra(FusionActionReceiver.EXTRA_ASK, askId)
      .putExtra(FusionActionReceiver.EXTRA_OPTION, optionId)
    return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }

  fun stop() {
    watching?.cancel()
    expanding?.cancel()
  }

  companion object {
    const val CHANNEL = "taku_island"
    const val TAG = "taku-fusion:"
    const val ID = 2811
    private const val LOG = "FusionNotch"
  }
}
