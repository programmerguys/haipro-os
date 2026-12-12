package org.agentos.agent.bridge.livelab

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
 * Live Lab's side of SystemUI's camera-cutout island: posts, updates and cancels one real `taku.island.v2` activity
 * (an ongoing notification, [LiveLabIslandPayloads]) and talks to SystemUI's island provider
 * (`content://com.android.systemui.island`, the same calls `cmd statusbar island …` makes) to expand or collapse its
 * card and to read what SystemUI decided. Nothing here draws an island: SystemUI is the only presenter.
 *
 * Authorization is SystemUI's: this package is platform-signed (the same identity Taku's conversation and Fusion
 * activities publish with), so `canShowIsland` answers `customAllowed` without an allow-list entry, and every
 * provider call is trusted. Live Lab shows `canShowIsland` so a refused image says why instead of failing silently.
 * Provider calls block on a binder: call them off the main thread.
 */
class LiveLabIsland(context: Context) {
  private val context = context.applicationContext
  private val manager = this.context.getSystemService(NotificationManager::class.java)

  init {
    runCatching {
      manager.createNotificationChannel(NotificationChannel(LiveLabIslandPayloads.CHANNEL, "Live Lab island tests", NotificationManager.IMPORTANCE_LOW))
    }
  }

  /** Posts (or updates in place) the activity. Null on success, else why it could not be posted. */
  fun post(state: LiveLabIslandPayloads.State, alert: Boolean): String? {
    if (!manager.areNotificationsEnabled()) return "notifications_disabled"
    val payload = LiveLabIslandPayloads.payload(state, alert)
    val pics = Bundle()
    for (key in LiveLabIslandPayloads.pics(state.scene)) pics.putParcelable(key, Icon.createWithResource(context, picture(key)))
    val actions = Bundle()
    val builder = Notification.Builder(context, LiveLabIslandPayloads.CHANNEL)
      .setSmallIcon(R.drawable.livelab_ic_task)
      .setContentTitle(LiveLabIslandPayloads.title(state))
      .setContentText(LiveLabIslandPayloads.text(state))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setCategory(Notification.CATEGORY_STATUS)
      .setContentIntent(actionIntent(LiveLabIslandPayloads.ACT_OPEN))
    for (key in LiveLabIslandPayloads.actions(state.scene)) {
      val action = Notification.Action.Builder(null as Icon?, LiveLabIslandPayloads.label(key), actionIntent(key)).build()
      actions.putParcelable(key, action)
      if (key != LiveLabIslandPayloads.ACT_OPEN) builder.addAction(action)
    }
    builder.addExtras(Bundle().apply {
      putString(EXTRA_PAYLOAD, payload.toString())
      putBundle(EXTRA_PICS, pics)
      putBundle(EXTRA_ACTIONS, actions)
    })
    return try {
      manager.notify(LiveLabIslandPayloads.TAG, LiveLabIslandPayloads.ID, builder.build())
      null
    } catch (e: RuntimeException) {
      "notify_failed:${e.javaClass.simpleName}"
    }
  }

  fun cancel() {
    runCatching { manager.cancel(LiveLabIslandPayloads.TAG, LiveLabIslandPayloads.ID) }
  }

  /** The posted notification's key (SystemUI's activity key), or null when none is up. */
  fun key(): String? = runCatching {
    manager.activeNotifications.firstOrNull { it.tag == LiveLabIslandPayloads.TAG && it.id == LiveLabIslandPayloads.ID }?.key
  }.getOrNull()

  /** `canShowIsland` for this package: `{ok, enabled, customAllowed, platformSigned, …}`. */
  fun canShow(): JSONObject = call("canShowIsland", context.packageName)

  /** SystemUI's whole island state (settings, activities, presentation, diagnostics for trusted callers). */
  fun state(): JSONObject = call("state", null)

  /**
   * Asks SystemUI to expand this activity's card, retrying while the notification lands (SystemUI hears it
   * asynchronously). Blocking: off the main thread.
   */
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

  /** Folds the open card back into its capsule (SystemUI refuses when no card is open). */
  fun collapse(): JSONObject = call("collapse", null)

  private fun call(method: String, arg: String?): JSONObject = try {
    context.contentResolver.call(PROVIDER, method, arg, null)?.getString("json")?.let(::JSONObject)
      ?: JSONObject().put("ok", false).put("error", "no_reply")
  } catch (e: IllegalArgumentException) {
    // Unknown authority: an image without the SystemUI island (stock AOSP, an emulator without the patch).
    JSONObject().put("ok", false).put("error", "no_island_provider")
  } catch (e: SecurityException) {
    JSONObject().put("ok", false).put("error", "security:${e.message?.take(80)}")
  } catch (e: Exception) {
    JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}:${e.message?.take(80)}")
  }

  /** Card buttons and the card body come back to Live Lab ([LiveLabActivity.onNewIntent]), one PendingIntent each. */
  private fun actionIntent(key: String): PendingIntent = PendingIntent.getActivity(
    context, key.hashCode(),
    Intent(context, LiveLabActivity::class.java).setAction(ACTION_ISLAND)
      .setData(Uri.parse("livelab://island/$key")).putExtra(EXTRA_ACTION_KEY, key)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
  )

  private fun picture(key: String): Int = when (key) {
    LiveLabIslandPayloads.PIC_PLANE -> R.drawable.livelab_ic_plane
    LiveLabIslandPayloads.PIC_DONE -> R.drawable.livelab_ic_done
    else -> R.drawable.livelab_ic_task
  }

  companion object {
    val PROVIDER: Uri = Uri.parse("content://com.android.systemui.island")
    const val EXTRA_PAYLOAD = "taku.island.v2"
    const val EXTRA_PICS = "taku.island.pics"
    const val EXTRA_ACTIONS = "taku.island.actions"
    const val ACTION_ISLAND = "org.agentos.agent.livelab.ISLAND_ACTION"
    const val EXTRA_ACTION_KEY = "org.agentos.agent.livelab.extra.ACTION_KEY"
    private const val EXPAND_ATTEMPTS = 10
    private const val EXPAND_RETRY_MS = 150L
  }
}
