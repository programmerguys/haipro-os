package org.agentos.agent.bridge.liveshell.notif

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * The live shell's notification listener. Inert until the user (or `cmd notification allow_listener
 * org.agentos.agent/org.agentos.agent.bridge.liveshell.notif.LiveNotificationListenerService`) grants it; then it
 * feeds [LiveNotifications.core] and carries out open / dismiss / reply for it ([ListenerPort]).
 */
class LiveNotificationListenerService : NotificationListenerService() {
  private val byKey = java.util.concurrent.ConcurrentHashMap<String, StatusBarNotification>()

  private val port = object : ListenerPort {
    override fun open(key: String): Boolean {
      val intent = byKey[key]?.notification?.contentIntent ?: return false
      return send(intent, null)
    }

    override fun dismiss(key: String) = cancelNotification(key)

    override fun reply(key: String, text: String): Boolean {
      val notification = byKey[key]?.notification ?: return false
      val action = notification.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() } ?: return false
      val inputs = action.remoteInputs.filter { it.allowFreeFormInput }.ifEmpty { return false }
      val target = action.actionIntent ?: return false
      val fill = Intent()
      RemoteInput.addResultsToIntent(inputs.toTypedArray(), fill, Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } })
      return send(target, fill)
    }
  }

  override fun onListenerConnected() {
    val active = try { activeNotifications?.toList().orEmpty() } catch (_: RuntimeException) { emptyList() }
    byKey.clear()
    active.forEach { byKey[it.key] = it }
    LiveNotifications.core(this).attach(port, active.mapNotNull { record(it) })
  }

  override fun onListenerDisconnected() {
    byKey.clear()
    LiveNotifications.core(this).detach(port)
  }

  override fun onDestroy() {
    byKey.clear()
    LiveNotifications.core(this).detach(port)
    super.onDestroy()
  }

  override fun onNotificationPosted(sbn: StatusBarNotification?) {
    sbn ?: return
    byKey[sbn.key] = sbn
    record(sbn)?.let { LiveNotifications.core(this).posted(it, port) }
  }

  override fun onNotificationRemoved(sbn: StatusBarNotification?) {
    sbn ?: return
    byKey.remove(sbn.key)
    LiveNotifications.core(this).removed(sbn.key, port)
  }

  private fun send(intent: PendingIntent, fill: Intent?): Boolean = try {
    // The live shell is on screen when the user taps, so the app may start the target from the background.
    val options = if (Build.VERSION.SDK_INT >= 34) {
      ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()
    } else null
    intent.send(this, 0, fill, null, null, null, options)
    true
  } catch (_: PendingIntent.CanceledException) {
    false
  }

  private fun record(sbn: StatusBarNotification): NotifRecord? = try {
    val notification = sbn.notification
    val extras = notification.extras
    val actions = notification.actions.orEmpty().map { NotifAction(it.title?.toString().orEmpty(), !it.remoteInputs.isNullOrEmpty()) }
    NotifRecord(
      key = sbn.key,
      packageName = sbn.packageName,
      appLabel = label(sbn.packageName),
      title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
      text = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
      subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
      postTime = sbn.postTime,
      category = notification.category,
      channelId = notification.channelId,
      groupKey = sbn.groupKey,
      groupSummary = notification.flags and Notification.FLAG_GROUP_SUMMARY != 0,
      ongoing = sbn.isOngoing,
      clearable = sbn.isClearable,
      openable = notification.contentIntent != null,
      replyable = actions.any { it.replyable },
      actions = actions,
    )
  } catch (_: RuntimeException) {
    null
  }

  private val labels = java.util.concurrent.ConcurrentHashMap<String, String>()

  private fun label(pkg: String): String? = labels[pkg] ?: try {
    packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString().also { labels[pkg] = it }
  } catch (_: Exception) {
    null
  }
}

/** The process-wide core and the grant check the module and the service share. */
object LiveNotifications {
  @Volatile private var core: NotificationBridgeCore? = null

  @Synchronized fun core(context: Context): NotificationBridgeCore {
    core?.let { return it }
    val app = context.applicationContext
    return NotificationBridgeCore(object : NotificationAccess {
      override fun permissionGranted(): Boolean = granted(app)
    }).also { core = it }
  }

  fun component(context: Context) = ComponentName(context.packageName, LiveNotificationListenerService::class.java.name)

  /**
   * The user granted this component in Settings › Notification access (the same record `cmd notification
   * allow_listener` writes). `NotificationManager.isNotificationListenerAccessGranted` is the public check; the
   * raw `enabled_notification_listeners` setting is not readable for apps targeting Android 12+.
   */
  fun granted(context: Context): Boolean = try {
    context.getSystemService(android.app.NotificationManager::class.java)?.isNotificationListenerAccessGranted(component(context)) == true
  } catch (_: RuntimeException) {
    false
  }

  /** The screen where the user grants it (the per-app page on Android 11+). */
  fun settingsIntent(context: Context): Intent =
    if (Build.VERSION.SDK_INT >= 30) {
      Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(context).flattenToString())
    } else {
      Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    }
}
