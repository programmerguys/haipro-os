package org.agentos.agent.live

import android.app.Application
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.agentos.agent.live.auth.ChatGptAccountStore
import org.agentos.agent.live.data.LiveSettings
import org.agentos.agent.live.log.SessionLogFiles
import org.agentos.agent.live.service.LiveService
import org.agentos.agent.live.service.LiveServiceHost
import org.agentos.agent.live.service.NotificationSnapshot
import org.agentos.agent.live.skydive.ScreenWebRtcFactory
import java.io.File

// One lazy host inside TakuAgent. State queries must not create an account store.
internal class TakuLiveHost private constructor(private val context: Application) : LiveServiceHost {
    companion object {
        var current: TakuLiveHost? = null
            private set

        @Synchronized
        fun get(context: Context): TakuLiveHost =
            current ?: TakuLiveHost(context.applicationContext as Application).also { current = it }

        /** Reading them needs no host. */
        fun logs(context: Context) =
            SessionLogFiles(File(context.filesDir, SessionLogFiles.DIRECTORY)) { Log.w("TakuLive", "log: cannot write, ${it.javaClass.simpleName}") }
    }

    /** Set while the panel is on screen: starts a session the way its own button does. */
    var panelStart: (() -> Unit)? = null
    val panelVisible get() = panelStart != null

    /** Null while sharing is paused, otherwise the time of the last explicit resume. */
    val backgroundSince = MutableStateFlow<Long?>(null)

    val settings by lazy { LiveSettings(context) }
    val accountStore by lazy { ChatGptAccountStore(context) }
    val webRtcFactory by lazy { ScreenWebRtcFactory(context) }
    val logs by lazy { logs(context) }

    val controller: LiveController by lazy {
        LiveController(
            app = context,
            settings = settings,
            accountStore = accountStore,
            webRtcFactory = webRtcFactory,
            logs = logs,
            backgroundSince = backgroundSince,
        )
    }

    init {
        LiveService.ensureChannel(context)
    }

    override fun isSessionActive(): Boolean = controller.isSessionActive()

    override fun wantsMicrophone(): Boolean = controller.wantsMicrophone()

    override fun notificationSnapshot(): NotificationSnapshot = controller.notificationSnapshot()

    override fun onEndFromNotification() = controller.endSession()

    override fun onToggleMuteFromNotification() = controller.toggleMute()

    override fun onServiceStoppedUnexpectedly(reason: String) = controller.interruptSession(reason)
}
