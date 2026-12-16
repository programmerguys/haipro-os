package io.github.colonelpanic8.freefall

import android.app.Application
import android.content.Context
import io.github.colonelpanic8.freefall.auth.ChatGptAccountStore
import io.github.colonelpanic8.freefall.data.FreefallSettings
import io.github.colonelpanic8.freefall.service.FreefallService
import io.github.colonelpanic8.freefall.service.FreefallServiceHost
import io.github.colonelpanic8.freefall.service.NotificationSnapshot
import io.github.colonelpanic8.freefall.skydive.ScreenWebRtcFactory
import kotlinx.coroutines.flow.MutableStateFlow

// One lazy host inside TakuAgent. State queries must not create an account store.
internal class TakuLiveHost private constructor(private val context: Application) : FreefallServiceHost {
    companion object {
        var current: TakuLiveHost? = null
            private set

        @Synchronized
        fun get(context: Context): TakuLiveHost =
            current ?: TakuLiveHost(context.applicationContext as Application).also { current = it }
    }

    /** Set while the panel is on screen: starts a session the way its own button does. */
    var panelStart: (() -> Unit)? = null
    val panelVisible get() = panelStart != null

    /** Null while sharing is paused, otherwise the time of the last explicit resume. */
    val backgroundSince = MutableStateFlow<Long?>(null)

    val settings by lazy { FreefallSettings(context) }
    val accountStore by lazy { ChatGptAccountStore(context) }
    val webRtcFactory by lazy { ScreenWebRtcFactory(context) }

    val controller: FreefallController by lazy {
        FreefallController(
            app = context,
            settings = settings,
            accountStore = accountStore,
            webRtcFactory = webRtcFactory,
            backgroundSince = backgroundSince,
        )
    }

    init {
        FreefallService.ensureChannel(context)
    }

    override fun isSessionActive(): Boolean = controller.isSessionActive()

    override fun wantsMicrophone(): Boolean = controller.wantsMicrophone()

    override fun notificationSnapshot(): NotificationSnapshot = controller.notificationSnapshot()

    override fun onEndFromNotification() = controller.endSession()

    override fun onToggleMuteFromNotification() = controller.toggleMute()

    override fun onServiceStoppedUnexpectedly(reason: String) = controller.interruptSession(reason)
}
