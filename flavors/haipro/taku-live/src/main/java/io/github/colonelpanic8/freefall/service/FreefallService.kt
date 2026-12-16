package io.github.colonelpanic8.freefall.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.colonelpanic8.freefall.TakuLivePanelActivity
import io.github.colonelpanic8.freefall.TakuLiveHost
import org.agentos.agent.home.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

enum class ServiceCoverage {
    NONE,
    SHORT_SERVICE,
    LONG_RUNNING,
}

data class NotificationSnapshot(
    val title: String,
    val details: String,
    val pausedInApp: Boolean,
    val micMuted: Boolean,
    val canToggleMic: Boolean,
)

interface FreefallServiceHost {
    fun isSessionActive(): Boolean

    fun wantsMicrophone(): Boolean

    fun notificationSnapshot(): NotificationSnapshot

    fun onEndFromNotification()

    fun onToggleMuteFromNotification()

    fun onServiceStoppedUnexpectedly(reason: String)
}

class FreefallService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var coverage = ServiceCoverage.NONE
    private var boundMicrophone = false
    private var lastContent: NotificationSnapshot? = null
    private val host get() = TakuLiveHost.current

    private val ticker =
        object : Runnable {
            override fun run() {
                if (coverage == ServiceCoverage.NONE) return
                refresh()
                handler.postDelayed(this, 1_000L)
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (coverage == ServiceCoverage.NONE && !promote()) {
            gate.startRejected()
            promotion.value = ServiceCoverage.NONE
            host?.onServiceStoppedUnexpectedly(START_DENIED)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_UPGRADE && coverage == ServiceCoverage.SHORT_SERVICE) {
            tryPromote(ServiceCoverage.LONG_RUNNING)
        }
        // Fulfil the foreground-service contract first. Do not release a waiting session
        // if notifications were disabled while Android was starting the service.
        if (gate.foregrounded()) {
            stopCoverage()
            return START_NOT_STICKY
        }
        if (!notificationsEnabled(this)) {
            stopForHiddenNotification()
            return START_NOT_STICKY
        }
        promotion.value = coverage
        when (intent?.action) {
            ACTION_END -> host?.onEndFromNotification()
            ACTION_TOGGLE_MIC -> host?.onToggleMuteFromNotification()
        }
        handler.removeCallbacks(ticker)
        if (coverage != ServiceCoverage.NONE) handler.post(ticker)
        return START_NOT_STICKY
    }

    private fun refresh() {
        val currentHost = host ?: return
        if (!currentHost.isSessionActive()) {
            stopCoverage()
            return
        }
        if (!notificationsEnabled(this)) {
            stopForHiddenNotification()
            return
        }
        val content = currentHost.notificationSnapshot()
        val wantedMic = currentHost.wantsMicrophone()
        try {
            if (wantedMic != boundMicrophone) {
                bind(buildNotification(content), coverage, wantedMic)
            } else if (content != lastContent) {
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildNotification(content))
            }
            lastContent = content
        } catch (_: RuntimeException) {
            stopForHiddenNotification()
        }
    }

    private fun promote(): Boolean {
        ensureChannel(this)
        if (tryPromote(ServiceCoverage.LONG_RUNNING)) return true
        if (Build.VERSION.SDK_INT >= 34 && tryPromote(ServiceCoverage.SHORT_SERVICE)) return true
        return false
    }

    private fun tryPromote(mode: ServiceCoverage): Boolean {
        val content =
            host?.notificationSnapshot()
                ?: NotificationSnapshot("Taku Live · 连接中", "正在共享屏幕", false, false, false)
        val wantedMic = host?.wantsMicrophone() == true
        try {
            bind(buildNotification(content), mode, wantedMic)
            lastContent = content
        } catch (_: SecurityException) {
            return false
        } catch (_: IllegalStateException) {
            return false
        }
        coverage = mode
        return true
    }

    private fun bind(
        notification: Notification,
        mode: ServiceCoverage,
        wantedMic: Boolean,
    ) {
        var refused = false
        if (Build.VERSION.SDK_INT < 30) {
            startForeground(NOTIFICATION_ID, notification)
        } else {
            val baseType =
                when {
                    Build.VERSION.SDK_INT < 34 -> 0
                    mode == ServiceCoverage.SHORT_SERVICE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                    else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
            if (wantedMic && mode == ServiceCoverage.LONG_RUNNING) {
                try {
                    startForeground(NOTIFICATION_ID, notification, baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } catch (_: SecurityException) {
                    refused = true
                    startForeground(NOTIFICATION_ID, notification, baseType)
                }
            } else {
                refused = wantedMic
                startForeground(NOTIFICATION_ID, notification, baseType)
            }
        }
        microphoneRefused = refused
        boundMicrophone = wantedMic
    }

    private fun buildNotification(snapshot: NotificationSnapshot): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, TakuLivePanelActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                1,
                Intent(this, FreefallService::class.java).apply { action = ACTION_END },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val builder =
            NotificationCompat
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_freefall)
                .setContentTitle(snapshot.title)
                .setContentText(snapshot.details)
                .setStyle(NotificationCompat.BigTextStyle().bigText(snapshot.details))
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setContentIntent(openIntent)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(0, "结束", stopIntent)
                .setPriority(NotificationCompat.PRIORITY_LOW)

        if (!snapshot.pausedInApp && snapshot.canToggleMic) {
            val muteIntent =
                PendingIntent.getService(
                    this,
                    2,
                    Intent(this, FreefallService::class.java).apply { action = ACTION_TOGGLE_MIC },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            builder.addAction(0, if (snapshot.micMuted) "取消静音" else "静音", muteIntent)
        } else if (snapshot.pausedInApp) {
            builder.addAction(0, "返回面板", openIntent)
        }
        return builder.build()
    }

    private fun stopForHiddenNotification() {
        host?.onServiceStoppedUnexpectedly(NOTIFICATION_REQUIRED)
        stopCoverage()
    }

    private fun stopCoverage() {
        coverage = ServiceCoverage.NONE
        promotion.value = ServiceCoverage.NONE
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        val unexpected = coverage != ServiceCoverage.NONE && host?.isSessionActive() == true
        coverage = ServiceCoverage.NONE
        if (promotion.value != null) promotion.value = ServiceCoverage.NONE
        gate.destroyed()
        if (unexpected) {
            host?.onServiceStoppedUnexpectedly("系统已停止 Taku Live。")
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) = timedOut()

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) = timedOut()

    private fun timedOut() {
        if (host?.isSessionActive() == true) {
            if (!notificationsEnabled(this)) return stopForHiddenNotification()
            if (tryPromote(ServiceCoverage.LONG_RUNNING)) {
                promotion.value = coverage
                return
            }
            host?.onServiceStoppedUnexpectedly(START_DENIED)
        }
        stopCoverage()
    }

    companion object {
        private const val CHANNEL_ID = "haipro.skydive"
        private const val NOTIFICATION_ID = 0x534B59
        private const val ACTION_UPGRADE = "io.github.colonelpanic8.freefall.UPGRADE"
        private const val ACTION_END = "io.github.colonelpanic8.freefall.END"
        private const val ACTION_TOGGLE_MIC = "io.github.colonelpanic8.freefall.TOGGLE_MIC"
        private const val START_DENIED = "系统不允许在后台继续会话。"
        internal const val NOTIFICATION_REQUIRED = "请在系统设置中允许应用通知，并开启「Taku Live」通知，以便随时结束共享。"

        @Volatile var microphoneRefused = false
            private set

        private val gate = ForegroundServiceGate()
        private val promotion = MutableStateFlow<ServiceCoverage?>(ServiceCoverage.NONE)

        /** A granted runtime permission does not mean the dedicated channel is enabled. */
        internal fun notificationsEnabled(context: Context): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) return false
                val manager = context.getSystemService(NotificationManager::class.java) ?: return false
                if (!manager.areNotificationsEnabled()) return false
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
                val channel = manager.getNotificationChannel(CHANNEL_ID) ?: return false
                channel.importance > NotificationManager.IMPORTANCE_NONE
            } catch (_: RuntimeException) {
                false
            }
        }

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Taku Live", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "共享屏幕时显示，可随时结束操作。"
                },
            )
        }

        fun retryUpgrade(context: Context) {
            if (promotion.value == ServiceCoverage.LONG_RUNNING || promotion.value == null) return
            if (TakuLiveHost.current?.isSessionActive() != true) return
            start(context, upgrade = true)
        }

        fun start(
            context: Context,
            upgrade: Boolean = false,
        ) {
            val previous = promotion.value
            promotion.value = null
            val ok =
                gate.requestStart {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, FreefallService::class.java).apply {
                            if (upgrade) action = ACTION_UPGRADE
                        },
                    )
                }
            if (!ok) {
                promotion.value = if (upgrade && previous == ServiceCoverage.SHORT_SERVICE) previous else ServiceCoverage.NONE
            }
        }

        suspend fun ensureStarted(context: Context): Boolean {
            if (!notificationsEnabled(context)) return false
            val current = promotion.value
            if (current != ServiceCoverage.LONG_RUNNING && current != ServiceCoverage.SHORT_SERVICE) start(context)
            val mode = promotion.first { it != null }
            return mode != ServiceCoverage.NONE
        }

        fun stop(context: Context) {
            if (gate.stopping()) {
                promotion.value = ServiceCoverage.NONE
                context.stopService(Intent(context, FreefallService::class.java))
            }
        }
    }
}
