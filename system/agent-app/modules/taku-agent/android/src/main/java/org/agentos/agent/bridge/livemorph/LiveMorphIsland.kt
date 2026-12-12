package org.agentos.agent.bridge.livemorph

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import org.agentos.agent.bridge.R
import org.json.JSONObject

/**
 * A Proactive scene on SystemUI's camera-cutout island: posts, replaces and cancels one `taku.island.v2` activity
 * ([LiveMorphIslandPayloads]) and asks SystemUI's island provider to expand its card. Nothing here draws an island:
 * SystemUI is the only presenter, and it authorizes this package as a platform-signed publisher (the same identity
 * Live Lab and Taku's conversation activities publish with).
 *
 * Used by [LiveMorphReceiver] (the broker's `livemorph` signal) and by Live Lab's one-tap Proactive demos when the
 * broker cannot be reached. [expand] blocks on a binder: call it off the main thread.
 */
class LiveMorphIsland @JvmOverloads constructor(context: Context, preview: Boolean = false) {
  private val tag = if (preview) "livemorph:preview" else LiveMorphIslandPayloads.TAG
  private val context = context.applicationContext
  private val manager = this.context.getSystemService(NotificationManager::class.java)

  init {
    runCatching {
      manager.createNotificationChannel(NotificationChannel(LiveMorphIslandPayloads.CHANNEL, "Living OS scenes", NotificationManager.IMPORTANCE_LOW))
    }
  }

  /** Posts (or replaces in place) the scene's activity. Null on success, else why not. */
  fun post(morph: LiveMorphIslandPayloads.Morph, now: Long = System.currentTimeMillis()): String? {
    if (!manager.areNotificationsEnabled()) return "notifications_disabled"
    val pics = Bundle()
    for (key in LiveMorphIslandPayloads.pics(morph)) pics.putParcelable(key, Icon.createWithResource(context, picture(key)))
    val actions = Bundle()
    val open = openHome()
    for (key in LiveMorphIslandPayloads.actions(morph)) {
      actions.putParcelable(key, Notification.Action.Builder(null as Icon?, LiveMorphIslandPayloads.label(key), open).build())
    }
    val builder = Notification.Builder(context, LiveMorphIslandPayloads.CHANNEL)
      .setSmallIcon(picture(LiveMorphIslandPayloads.pics(morph).first()))
      .setContentTitle(LiveMorphIslandPayloads.title(morph, now))
      .setContentText(LiveMorphIslandPayloads.text(morph, now))
      .setOngoing(true)
      .setTimeoutAfter((morph.until - now).coerceAtLeast(1L))
      .setOnlyAlertOnce(true)
      .setCategory(Notification.CATEGORY_STATUS)
      .setContentIntent(open)
      .addExtras(Bundle().apply {
        putString(EXTRA_PAYLOAD, LiveMorphIslandPayloads.payload(morph, now).toString())
        putBundle(EXTRA_PICS, pics)
        putBundle(EXTRA_ACTIONS, actions)
      })
    return try {
      manager.notify(tag, LiveMorphIslandPayloads.ID, builder.build())
      null
    } catch (e: RuntimeException) {
      "notify_failed:${e.javaClass.simpleName}"
    }
  }

  fun cancel(): Boolean = runCatching { manager.cancel(tag, LiveMorphIslandPayloads.ID) }.isSuccess

  /** The posted activity's key, or null when no scene is up. */
  fun key(): String? = runCatching {
    manager.activeNotifications.firstOrNull { it.tag == tag && it.id == LiveMorphIslandPayloads.ID }?.key
  }.getOrNull()

  /** Asks SystemUI to expand the card, retrying while the notification lands. Blocking: off the main thread. */
  fun expand(): JSONObject {
    var last = JSONObject().put("ok", false).put("error", "not_posted")
    repeat(EXPAND_ATTEMPTS) {
      val key = key()
      if (key != null) {
        last = call("expand", key)
        if (last.optBoolean("ok")) return last
      }
      Thread.sleep(EXPAND_RETRY_MS)
    }
    return last
  }

  private fun call(method: String, arg: String?): JSONObject = try {
    context.contentResolver.call(PROVIDER, method, arg, null)?.getString("json")?.let(::JSONObject)
      ?: JSONObject().put("ok", false).put("error", "no_reply")
  } catch (e: IllegalArgumentException) {
    JSONObject().put("ok", false).put("error", "no_island_provider")
  } catch (e: Exception) {
    JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}:${e.message?.take(80)}")
  }

  /** The card opens the desktop, where the scene's live subpage is one swipe away. */
  private fun openHome(): PendingIntent = PendingIntent.getActivity(
    context, OPEN_REQUEST,
    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  private fun picture(key: String): Int = when (key) {
    LiveMorphIslandPayloads.PIC_PLANE -> R.drawable.livelab_ic_plane
    LiveMorphIslandPayloads.PIC_FOCUS -> R.drawable.livelab_ic_task
    else -> R.drawable.livelab_ic_done
  }

  companion object {
    val PROVIDER: Uri = Uri.parse("content://com.android.systemui.island")
    const val EXTRA_PAYLOAD = "taku.island.v2"
    const val EXTRA_PICS = "taku.island.pics"
    const val EXTRA_ACTIONS = "taku.island.actions"
    private const val OPEN_REQUEST = 2911
    private const val EXPAND_ATTEMPTS = 10
    private const val EXPAND_RETRY_MS = 150L
  }
}
