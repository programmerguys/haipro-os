package org.agentos.agent.bridge.shells

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Log

/**
 * The Live Update half of [LockscreenDualTrackShell]: one ongoing notification per process.
 *
 * Android 16 (API 36) and later: `Notification.ProgressStyle` with `setRequestPromotedOngoing(true)`
 * and a status chip, which SystemUI may promote to a Live Update on AOD and the lock screen (the user
 * and SystemUI decide; an unpromoted one is still an ongoing notification). Earlier releases: a plain
 * ongoing notification with `setProgress`. Posting never throws back into the shell.
 */
class LiveUpdateNotifier(
  private val context: Context,
  private val smallIcon: Icon,
  private val contentIntent: PendingIntent?,
) {
  private val manager = context.getSystemService(NotificationManager::class.java)

  fun post(content: LockscreenDualTrackShell.LiveContent) {
    val nm = manager ?: return
    runCatching {
      nm.createNotificationChannel(NotificationChannel(CHANNEL, "Live updates", NotificationManager.IMPORTANCE_DEFAULT).apply { setShowBadge(false) })
      nm.notify(TAG, ID, build(content))
    }.onFailure { Log.w(TAG, "live update unavailable", it) }
  }

  fun cancel() { runCatching { manager?.cancel(TAG, ID) } }

  private fun build(content: LockscreenDualTrackShell.LiveContent): Notification {
    val builder = Notification.Builder(context, CHANNEL).setSmallIcon(smallIcon)
      .setContentTitle(content.title).setContentText(content.text)
      .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
      .setVisibility(Notification.VISIBILITY_PUBLIC)
    contentIntent?.let(builder::setContentIntent)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
      val style = Notification.ProgressStyle()
      if (content.progress in 0..100) style.setProgress(content.progress) else style.setProgressIndeterminate(true)
      builder.setStyle(style).setRequestPromotedOngoing(true)
      content.chip?.let(builder::setShortCriticalText)
    } else {
      builder.setProgress(100, content.progress.coerceIn(0, 100), content.progress !in 0..100)
    }
    return builder.build()
  }

  private companion object {
    const val TAG = "TakuLockscreenLive"
    const val CHANNEL = "taku_lockscreen_live"
    const val ID = 7301
  }
}
