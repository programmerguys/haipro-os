package org.agentos.agent.home.island

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.TakuLiveCodex
import org.agentos.agent.home.assistant.TakuLiveTask
import org.json.JSONObject

/**
 * The tasks that were handed over in Taku Live, on the system's island. Each is a silent notification of its own, which
 * SystemUI shows as a capsule. Its card opens by itself when the task was sent and when it is over ([TakuLiveTaskMotion]),
 * and [TakuLiveTaskCardService] draws it. Where the island is missing, or may not open now, the notification is all there is.
 * Main thread, except for what talks to SystemUI.
 */
internal class TakuLiveTaskIsland private constructor(private val app: Context) : TakuLiveTask.View {
  /** What the notification says, and where it leads: both change on their own. */
  private data class Posted(val payload: String, val ended: Boolean, val target: Uri?)

  private class Entry(val card: TakuLiveTaskCard) {
    val motion = TakuLiveTaskMotion()
    lateinit var task: TakuLiveTask
    var posted: Posted? = null
    /** Its card is turning into the capsule. SystemUI still calls it open. */
    var closing = false
  }

  private val main = Handler(Looper.getMainLooper())
  private val notifications = app.getSystemService(NotificationManager::class.java)
  private val systemUi = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
  private val entries = LinkedHashMap<String, Entry>()
  private val turn = Runnable(::next)
  /** The card that SystemUI was asked to open, until it answered. */
  private var opening: String? = null

  private val watcher = object : ContentObserver(main) {
    override fun onChange(selfChange: Boolean) = look()
  }
  private var watching = false
  private var looking = false

  init {
    notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Taku activities", NotificationManager.IMPORTANCE_LOW))
  }

  override fun show(task: TakuLiveTask) {
    check(Looper.myLooper() == Looper.getMainLooper())
    val entry = entries.getOrPut(task.id) { Entry(TakuLiveTaskCard(task.id)) }
    entry.task = task
    entry.motion.state(task.state, SystemClock.uptimeMillis())
    told(task)
    post(entry)
    next()
  }

  private fun post(entry: Entry) {
    val task = entry.task
    val face = TakuLiveTaskFace.of(app, task, entry.motion.accepted, entry.motion.settled)
    entry.card.show(face, entry.motion.accepted, SystemClock.uptimeMillis())
    val payload = TakuLiveTaskPayload.of(task.id, face, "${app.packageName}/${TakuLiveTaskCardService::class.java.name}", dots = app.packageName == TAKU_AGENT)
    val now = Posted(payload.toString(), task.state.ended, target(task))
    if (now == entry.posted) return
    entry.posted = now
    val mark = Icon.createWithResource(app, TakuLiveTaskCardView.markOf(task.worker))
    val small = Icon.createWithResource(app, app.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
    val open = intent(task)
    val notification = Notification.Builder(app, CHANNEL).setSmallIcon(small)
      .setContentTitle(face.title).setContentText(face.line).setWhen(task.startedAt).setShowWhen(true)
      .setCategory(Notification.CATEGORY_STATUS).setOnlyAlertOnce(true).setOngoing(!task.state.ended)
      .setVisibility(Notification.VISIBILITY_PRIVATE)
      // The request is the user's own words. A locked phone says only what became of it.
      .setPublicVersion(Notification.Builder(app, CHANNEL).setSmallIcon(small).setContentTitle(face.title).build())
      .setContentIntent(open)
      .addExtras(Bundle().apply {
        putString("taku.island.v2", payload.toString())
        putBundle("taku.island.pics", Bundle().apply { putParcelable(TakuLiveTaskPayload.MARK, mark) })
        putBundle("taku.island.actions", Bundle().apply {
          putParcelable(TakuLiveTaskPayload.OPEN, Notification.Action.Builder(null as Icon?, app.getString(R.string.taku_task_open), open).build())
        })
      }).build()
    runCatching { notifications.notify(TAG + task.id, ID, notification) }.onFailure { Log.w(LOG, "A task is not on the island", it) }
    watch(true)
  }

  /** Does what is due, and comes back when the next thing is. */
  private fun next() {
    main.removeCallbacks(turn)
    val now = SystemClock.uptimeMillis()
    for (entry in entries.values.toList()) when (entry.motion.due(now)) {
      TakuLiveTaskMotion.Act.CLOSE -> close(entry)
      TakuLiveTaskMotion.Act.LEAVE -> {
        entries -= entry.task.id
        notifications.cancel(TAG + entry.task.id, ID)
      }
      null -> Unit
    }
    if (entries.isEmpty()) return watch(false)
    val open = entries.values.firstOrNull { it.motion.open }
    // The user has just spoken: what came of it goes first. An answer waits until the card in front has been read.
    val wants = entries.values.filter { it.motion.wantsCard(now) && it.task.id != opening && !it.closing }
    wants.lastOrNull { !it.task.state.ended && it.task.state != TakuLiveTask.State.NEEDS_USER }?.let { return open(it, over = true) }
    if (open == null && opening == null) wants.firstOrNull()?.let { return open(it, over = false) }
    val due = entries.values.mapNotNull { if (it.motion.wantsCard(now)) now + WAIT_MS else it.motion.next() }.minOrNull() ?: return
    main.postDelayed(turn, (due - now).coerceAtLeast(10))
  }

  /** [over]: also over a card of somebody else. Otherwise that one stays, and the capsule has to do. */
  private fun open(entry: Entry, over: Boolean) {
    val id = entry.task.id
    val posted = entry.posted?.payload?.let { JSONObject(it).getJSONObject("expanded").optString("body") }
    opening = id
    systemUi.launch {
      var opened = false
      for (attempt in 1..OPEN_ATTEMPTS) {
        val state = read()
        // No island on this system.
        if (state == null && attempt > 2) break
        val key = state?.let { key(it, id) }
        // It may still have what was posted before.
        if (key != null && (attempt > OPEN_ATTEMPTS / 2 || body(state, key) == posted)) {
          val front = state.optJSONObject("presentation")?.optJSONObject("card")?.optString("key").orEmpty()
          if (!over && front.isNotEmpty() && front != key && entries(state, front)) break
          opened = call("expand", key)
          // At least in front of a recording, whose capsule would hide it.
          if (!opened) call("select", key)
          break
        }
        delay(OPEN_RETRY_MS)
      }
      withContext(Dispatchers.Main) {
        if (opening == id) opening = null
        val now = SystemClock.uptimeMillis()
        if (opened) {
          entries.values.filter { it !== entry && it.motion.open }.forEach { shut(it, now) }
          entry.motion.opened(now, byUser = false)
        } else entry.motion.refused()
        next()
      }
    }
  }

  private fun entries(state: JSONObject, front: String): Boolean {
    val all = state.optJSONArray("activities") ?: return true
    for (i in 0 until all.length()) {
      val item = all.getJSONObject(i)
      if (item.optString("key") == front) return token(item)?.startsWith(TakuLiveTaskPayload.token("")) != true
    }
    return true
  }

  private fun close(entry: Entry) {
    val now = SystemClock.uptimeMillis()
    shut(entry, now)
    val moving = ValueAnimator.areAnimatorsEnabled()
    if (moving) entry.card.close(now)
    entry.closing = true
    val id = entry.task.id
    systemUi.launch {
      // SystemUI takes a card away at once. What the user sees closing is drawn by the card itself.
      if (moving) delay(CLOSE_MS)
      val state = read()
      val front = state?.optJSONObject("presentation")?.optJSONObject("card")?.optString("key").orEmpty()
      if (state != null && front.isNotEmpty() && front == key(state, id)) call("collapse", null)
      withContext(Dispatchers.Main) {
        entry.closing = false
        next()
      }
    }
  }

  /** From now on its card says that it is at work, and no longer that it was sent. Not while it is still to be seen. */
  private fun shut(entry: Entry, now: Long) {
    entry.motion.closed(now)
    main.postDelayed({ if (entries[entry.task.id] === entry && !entry.motion.open) post(entry) }, CLOSING_MS)
  }

  private fun watch(on: Boolean) {
    if (on == watching) return
    watching = on
    if (on) runCatching { app.contentResolver.registerContentObserver(SystemIslandBridge.URI, true, watcher) }
    else app.contentResolver.unregisterContentObserver(watcher)
  }

  /** The user opens and closes cards too. */
  private fun look() {
    if (looking) return
    looking = true
    systemUi.launch {
      delay(LOOK_MS)
      withContext(Dispatchers.Main) { looking = false }
      val state = read() ?: return@launch
      val front = state.optJSONObject("presentation")?.optJSONObject("card")?.optString("key").orEmpty()
      val keys = keys(state)
      withContext(Dispatchers.Main) {
        if (opening != null) return@withContext
        val now = SystemClock.uptimeMillis()
        for (entry in entries.values) {
          val up = front.isNotEmpty() && keys[TakuLiveTaskPayload.token(entry.task.id)] == front
          if (up && !entry.motion.open && !entry.closing) entry.motion.opened(now, byUser = true)
          if (!up && entry.motion.open) shut(entry, now)
        }
        next()
      }
    }
  }

  private fun read(): JSONObject? = runCatching {
    app.contentResolver.call(SystemIslandBridge.URI, "state", null, null)?.getString("json")?.let(::JSONObject)?.takeIf { it.optBoolean("ok") }
  }.getOrNull()

  private fun call(method: String, key: String?): Boolean = runCatching {
    app.contentResolver.call(SystemIslandBridge.URI, method, key, null)?.getString("json")?.let { JSONObject(it).optBoolean("ok") } == true
  }.getOrDefault(false)

  private fun token(activity: JSONObject): String? = activity.optJSONObject("payload")?.optJSONObject("expanded")
    ?.optJSONObject("content")?.optString("token")?.takeIf { activity.optString("package") == app.packageName }

  private fun body(state: JSONObject, key: String): String? {
    val all = state.optJSONArray("activities") ?: return null
    return (0 until all.length()).map(all::getJSONObject).firstOrNull { it.optString("key") == key }
      ?.optJSONObject("payload")?.optJSONObject("expanded")?.optString("body")
  }

  private fun keys(state: JSONObject): Map<String, String> {
    val all = state.optJSONArray("activities") ?: return emptyMap()
    return (0 until all.length()).mapNotNull { i -> all.getJSONObject(i).let { item -> token(item)?.let { it to item.optString("key") } } }.toMap()
  }

  private fun key(state: JSONObject, id: String): String? = keys(state)[TakuLiveTaskPayload.token(id)]

  /**
   * The page that shows the work itself: a computer's run with its whole conversation, or, until the computer has
   * answered, the same page waiting for it. A task on the background screen is watched there. Null: the conversation
   * with TAKU holds the task, or says why no computer took it.
   */
  private fun target(task: TakuLiveTask): Uri? = when (task.worker) {
    TakuLiveTask.Worker.CODEX -> {
      val page = Uri.Builder().scheme("taku-agent").authority("").path("/remote-task")
      when {
        task.runId != null -> page.appendQueryParameter("taskId", task.runId).build()
        !task.state.ended -> page.appendQueryParameter("title", TakuLiveCodex.title(task.request)).appendQueryParameter("since", "${task.startedAt}").build()
        else -> null
      }
    }
    TakuLiveTask.Worker.SCREEN -> Uri.parse("taku-agent://workspaces").takeUnless { task.state.ended }
    TakuLiveTask.Worker.TAKU -> null
  }

  private fun intent(task: TakuLiveTask): PendingIntent {
    val intent = Intent().setClassName(app.packageName, "org.agentos.agent.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val target = target(task)
    if (target != null) intent.setAction(Intent.ACTION_VIEW).setData(target)
    else intent.setData(Uri.Builder().scheme("taku-live-task").authority("open").appendPath(task.id).build()).putExtra("threadId", task.threadId)
    return PendingIntent.getActivity(app, task.id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }

  companion object {
    const val TAG = "taku-live-task:"
    const val ID = 2821
    private const val CHANNEL = "taku_island"
    private const val TAKU_AGENT = "org.agentos.agent"
    private const val LOG = "TakuLiveIsland"
    private const val OPEN_ATTEMPTS = 14
    private const val OPEN_RETRY_MS = 90L
    private const val WAIT_MS = 300L
    private const val LOOK_MS = 60L

    private const val CLOSE_MS = 330L

    /** Until nothing of the card is to be seen any more. */
    private const val CLOSING_MS = 600L

    private var instance: TakuLiveTaskIsland? = null

    @Synchronized fun of(context: Context): TakuLiveTaskIsland =
      instance ?: TakuLiveTaskIsland(context.applicationContext ?: context).also { instance = it }

    /** The card for SystemUI's [token]. */
    fun card(token: String?): TakuLiveTaskCard? = instance?.entries?.values?.firstOrNull { TakuLiveTaskPayload.token(it.task.id) == token }?.card

    /** A tap on the card. SystemUI may start an activity at any time, this app not while another one is in front. */
    fun open(context: Context, id: String) {
      val island = instance ?: return
      val intent = island.entries[id]?.let { island.intent(it.task) } ?: return
      island.systemUi.launch {
        val key = island.read()?.let { island.key(it, id) }
        if (key == null || !island.call("open", key)) runCatching { intent.send() }.onFailure { Log.w(LOG, "Cannot open a task", it) }
      }
    }

    /** A swipe up on the card. */
    fun close(id: String) {
      instance?.run { entries[id]?.takeIf { it.motion.open }?.let { close(it); next() } }
    }

    /** What an earlier process left behind: nobody follows those tasks any more. Any thread. */
    fun clearLeftovers(context: Context) {
      val notifications = context.getSystemService(NotificationManager::class.java) ?: return
      runCatching {
        notifications.activeNotifications.filter { it.id == ID && it.tag?.startsWith(TAG) == true && instance?.entries?.containsKey(it.tag.removePrefix(TAG)) != true }
          .forEach { notifications.cancel(it.tag, ID) }
      }
    }

    /** The conversations that this island reports on, and the wall clock time until which it does. */
    private val reported = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun told(task: TakuLiveTask) {
      val thread = task.threadId?.takeIf { it.isNotEmpty() } ?: return
      reported[thread] = if (task.state.ended) System.currentTimeMillis() + SAME_END_MS else Long.MAX_VALUE
    }

    /** Whether the task in conversation [threadId], which last changed [at], is already told here. */
    fun tells(threadId: String?, at: Long): Boolean = threadId?.let(reported::get)?.let { at <= it } == true

    /** The broker writes down the end of a task a little after its answer. */
    private const val SAME_END_MS = 30_000L
  }
}
