// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import org.json.JSONObject

/**
 * Fusion FM-1 (contract §3.2 "任务通知"), called by [TaskNotificationReceiver] before its shared notification 42: one
 * notification per task instead of one for all.
 *
 * - Channel `taku_tasks`, IMPORTANCE_LOW (no sound, no vibration, no heads-up), no badge; every post alerts once.
 * - One notification per task: tag `task:<id>`, id [ID]. Its title says the state in words ("Running", "Needs you",
 *   "Done", "Didn't finish") and the task; tapping it opens that conversation in TAKU (its thread), or TAKU itself.
 * - Running is a plain ongoing notification. It never asks to be promoted (red line R6), so SystemUI never draws it
 *   as a capsule with text.
 * - Needs you carries one button, "View", which asks for an unlock first. On the lock screen only the title shows,
 *   never the question itself.
 * - A task the user stopped takes its notification away; only the newest three finished ones stay.
 * - The shared notification 42 of older builds is cancelled once.
 *
 * Returning false (an unknown state) leaves the update to the receiver's existing path.
 */
internal object FusionTaskNotices {
    const val CHANNEL = "taku_tasks"
    const val ID = 2812
    private const val LEGACY_ID = 42
    private const val PREFS = "fusion_task_notices"
    private const val KEEP_ENDED = 3

    @JvmStatic
    fun handle(context: Context, taskId: String, state: JSONObject): Boolean {
        val words = FusionTaskNoticesText.Words(context.getString(R.string.fusion_notch_task_running), context.getString(R.string.fusion_notch_task_needs),
            context.getString(R.string.fusion_notch_task_done), context.getString(R.string.fusion_notch_task_failed),
            context.getString(R.string.fusion_notch_task_view))
        val notice = FusionTaskNoticesText.notice(state, words) ?: return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.fusion_notch_task_channel),
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        retireLegacy(context, manager)
        val tag = "task:$taskId"
        if (notice.cancel) {
            manager.cancel(tag, ID)
            return true
        }
        val open = PendingIntent.getActivity(context, taskId.hashCode(), openIntent(context, taskId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val icon = Icon.createWithResource(context, R.drawable.ic_stat_taku)
        val public = Notification.Builder(context, CHANNEL).setSmallIcon(icon).setContentTitle(notice.publicTitle).build()
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(notice.title)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(notice.ongoing)
            .setAutoCancel(!notice.ongoing)
            .setShowWhen(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setCategory(if (notice.ongoing) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
        if (notice.text.isNotEmpty()) builder.setContentText(notice.text).setStyle(Notification.BigTextStyle().bigText(notice.text))
        if (notice.view) {
            builder.addAction(Notification.Action.Builder(null as Icon?, words.view, open).setAuthenticationRequired(true).build())
        }
        manager.notify(tag, ID, builder.build())
        trimEnded(manager)
        return true
    }

    /**
     * Every chat turn is a task, so finished ones would pile up in the shade: only the newest [KEEP_ENDED] finished
     * notices stay (running and needs-you ones always stay; the -1 page keeps the rest).
     */
    private fun trimEnded(manager: NotificationManager) {
        runCatching {
            manager.activeNotifications
                .filter { it.id == ID && it.tag?.startsWith("task:") == true && !it.isOngoing &&
                    it.notification.actions.isNullOrEmpty() }
                .sortedByDescending { it.postTime }
                .drop(KEEP_ENDED)
                .forEach { manager.cancel(it.tag, ID) }
        }
    }

    /** TAKU on the task's conversation (or TAKU itself), one PendingIntent per task. */
    private fun openIntent(context: Context, taskId: String): Intent {
        val thread = TaskDetails.notificationThread(context.filesDir, taskId)
        return Intent().setClassName("org.agentos.agent", "org.agentos.agent.MainActivity")
            .setData(Uri.fromParts("taku-task", taskId, null))
            .apply { if (thread != null) putExtra("threadId", thread) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    /** The shared notification 42 is taken away once; afterwards every task has its own. */
    private fun retireLegacy(context: Context, manager: NotificationManager) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("legacyRetired", false)) return
        manager.cancel(LEGACY_ID)
        prefs.edit().putBoolean("legacyRetired", true).apply()
    }
}
