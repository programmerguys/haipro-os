package org.agentos.agent.live

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.home.assistant.TakuLiveVoice
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.live.data.LiveBackend
import org.agentos.agent.live.data.SpeechVoice
import org.agentos.agent.live.data.ThemeMode
import org.agentos.agent.live.local.LanPermission
import org.agentos.agent.live.recording.FilmConsent
import org.agentos.agent.live.service.LiveService
import org.agentos.agent.live.ui.DictateSpeech
import org.agentos.agent.live.ui.DictationResult
import org.agentos.agent.live.ui.PanelActions
import org.agentos.agent.live.ui.PanelState
import org.agentos.agent.live.ui.TakuLivePanel

class TakuLivePanelActivity : ComponentActivity() {
    /** Null [text] starts by voice. */
    private class Start(
        val text: String?,
    )

    private val host by lazy { TakuLiveHost.get(this) }
    private var settingsOpen by mutableStateOf(false)
    private var pendingPrompt: String? = null
    private var awaitingMicPermission = false
    private var dictating = false
    private var resumeOnHide = false
    private var waitingForNotification = false
    private var startPending by mutableStateOf(false)

    /** Waiting for the user to agree to this start. */
    private var confirming by mutableStateOf<Start?>(null)
    private var preview: TakuLiveVoice? = null
    private var previewing by mutableStateOf(false)

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val waiting = awaitingMicPermission
            val prompt = pendingPrompt
            awaitingMicPermission = false
            pendingPrompt = null
            if (!waiting) return@registerForActivityResult
            if (!granted && prompt == null) {
                toast("请允许麦克风访问，或输入文字指令。")
            } else if (requireSessionNotification()) {
                host.controller.startOrFollowUp(prompt, ::returnToSharedApp)
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!waitingForNotification) return@registerForActivityResult
            waitingForNotification = false
            val prompt = pendingPrompt
            pendingPrompt = null
            if (granted) beginApproved(prompt) else toast("请允许会话通知，便于随时结束共享。")
        }

    /** A refusal does not stop anything: an address in a VPN works without this, and the session says what is missing. */
    private val lanPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val next = afterLanPermission
            afterLanPermission = null
            next?.invoke()
        }
    private var afterLanPermission: (() -> Unit)? = null

    private val dictation =
        registerForActivityResult(DictateSpeech()) { result ->
            dictating = false
            when (result) {
                is DictationResult.Heard -> submit(result.text)
                DictationResult.Cancelled -> Unit
                is DictationResult.Failed -> toast(result.reason)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!org.agentos.agent.home.ScreenState.usable(this)) { finish(); return }
        // The ordinary controls must work on a mirrored display. The login code
        // lives in a separate, always-secure window, never in this window.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (opensSettings(intent)) settingsOpen = true
        val controller = host.controller
        setContent {
            val settings by controller.settings.state.collectAsState()
            val session by controller.sessionState.collectAsState()
            val account by controller.account.collectAsState()
            val signIn by controller.signInState.collectAsState()
            val screenReady by controller.screenReady.collectAsState()
            val recording by controller.recording.collectAsState()
            val dark =
                when (settings.themeMode) {
                    ThemeMode.SYSTEM -> isSystemInDarkTheme()
                    ThemeMode.LIGHT -> false
                    ThemeMode.DARK -> true
                }
            // The panel's own theme may differ from the phone's, so the status bar icons follow the panel.
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).run {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            TakuTheme(dark) {
                TakuLivePanel(
                    PanelState(
                        session = session,
                        settings = settings,
                        account = account,
                        signIn = signIn,
                        screenReady = screenReady,
                        settingsOpen = settingsOpen,
                        confirming = confirming != null,
                        starting = startPending,
                        previewing = previewing,
                        recording = recording,
                    ),
                    actions,
                )
            }
        }
    }

    private val actions =
        object : PanelActions {
            private val controller get() = host.controller
            private val settings get() = host.settings

            override fun submit(text: String?) = this@TakuLivePanelActivity.submit(text)

            override fun agree(alwaysOnLongPress: Boolean) {
                val start = confirming ?: return
                afterTaps {
                    confirming = null
                    if (!inFront()) return@afterTaps
                    if (alwaysOnLongPress) settings.setLongPressStartByUser(true)
                    beginApproved(start.text)
                }
            }

            override fun decline() {
                if (!startPending) confirming = null
            }

            override fun dictate() = launchDictation()

            override fun resume() = returnToSharedApp()

            override fun end() = controller.endSession()

            override fun dismissError() = controller.clearErrorBanner()

            override fun openSettings() {
                settingsOpen = true
            }

            override fun closeSettings() {
                settingsOpen = false
            }

            override fun openScreenAccess() {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    toast("请从系统设置打开无障碍服务。")
                }
            }

            override fun startSignIn() = controller.startSignIn()

            override fun cancelSignIn() = controller.cancelSignIn()

            override fun signOut() = controller.signOut()

            override fun setLiveMic(on: Boolean) {
                settings.setLiveMic(on)
                controller.clearErrorBanner()
            }

            override fun setLongPressStart(on: Boolean) = settings.setLongPressStartByUser(on)

            override fun setSpeech(on: Boolean) = settings.setSpeech(on)

            override fun setSpeechVoice(voice: SpeechVoice) = settings.setSpeechVoice(voice)

            override fun setSpeechSpeed(speed: Float) = settings.setSpeechSpeed(speed)

            override fun setFishKey(key: String?) = settings.setFishKey(key)

            override fun setBackend(backend: LiveBackend) {
                settings.setBackendByUser(backend)
                controller.clearErrorBanner()
                controller.warmUp(connect = true)
                withLanPermission {}
            }

            override fun setQwenKey(key: String?) = controller.setQwenKey(key)

            override fun setQwenWorkspace(text: String) = settings.setQwenWorkspace(text)

            override fun setLocalUrl(text: String) = settings.setLocalUrlByUser(text)

            override fun setDailyLimit(yuan: Int) {
                settings.setDailyLimitByUser(yuan)
                controller.clearErrorBanner()
            }

            override fun setRecordSession(on: Boolean) = controller.setRecordSession(on)

            override fun setApproveInAdvance(on: Boolean) = controller.settings.setApproveInAdvanceByUser(on)

            override fun setFishWhole(on: Boolean) = settings.setFishWhole(on)

            override fun togglePreview() = this@TakuLivePanelActivity.togglePreview()

            override fun setEffort(effort: String) = settings.setEffort(effort)

            override fun setThemeMode(mode: ThemeMode) = settings.setThemeMode(mode)
        }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (opensSettings(intent)) settingsOpen = true
    }

    override fun onStart() {
        super.onStart()
        host.panelStart = { beginApproved(null) }
        resumeOnHide = false
        SystemTakuLive.pause()
    }

    override fun onResume() {
        super.onResume()
        if (host.controller.isSessionActive() && requireSessionNotification()) {
            LiveService.retryUpgrade(this)
        }
        host.controller.refreshScreenReady()
        host.controller.warmUp(connect = true)
    }

    override fun onStop() {
        host.panelStart = null
        stopPreview()
        if (resumeOnHide && !dictating && host.controller.isSessionActive()) {
            if (requireSessionNotification()) SystemTakuLive.share()
        } else if (!dictating && !FilmConsent.asking && !isChangingConfigurations && host.controller.isSessionActive()) {
            // Leaving a paused panel by Back/Home must never resume capture.
            host.controller.endSession()
        }
        resumeOnHide = false
        super.onStop()
    }

    // A wake gesture, an IPC open and a notification tap may only open this panel. A fresh session needs a visible,
    // local confirmation, or the standing one the user gave for the power button.
    private fun submit(text: String?) {
        if (host.controller.isSessionActive()) {
            if (requireSessionNotification()) host.controller.startOrFollowUp(text, ::returnToSharedApp)
            return
        }
        // Without the question, a second tap must still land here and not on the app underneath.
        if (host.settings.current.longPressStart) return afterTaps { if (inFront()) beginApproved(text) }
        confirming = Start(text)
    }

    private fun afterTaps(action: () -> Unit) {
        if (startPending) return
        startPending = true
        window.decorView.postDelayed({
            startPending = false
            if (!isDestroyed && !isFinishing) action()
        }, SECOND_TAP_MS)
    }

    /** The chosen voice the way a reply uses it, so a wrong key or a missing network shows up here first. */
    private fun togglePreview() {
        if (previewing) return stopPreview()
        stopPreview()
        val voice = TakuLiveVoice(this, host.settings, onAudible = {}) { previewing = it }
        preview = voice
        previewing = true
        val problem = voice.say(PREVIEW) ?: return
        stopPreview()
        toast("手机现在无法朗读：$problem")
    }

    private fun stopPreview() {
        preview?.close()
        preview = null
        previewing = false
    }

    private fun inFront() =
        lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED && org.agentos.agent.home.ScreenState.usable(this)

    private fun beginApproved(text: String?) = withLanPermission { begin(text) }

    private fun withLanPermission(next: () -> Unit) {
        if (host.settings.current.backend != LiveBackend.LOCAL || LanPermission.granted(this)) return next()
        afterLanPermission = next
        lanPermission.launch(LanPermission.NAME)
    }

    private fun begin(text: String?) {
        val controller = host.controller
        if (!controller.isSessionActive() && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingPrompt = text
            waitingForNotification = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (!requireSessionNotification()) return
        val needsMic =
            !controller.sessionState.value.active &&
                controller.settings.current.liveMic &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        if (needsMic) {
            pendingPrompt = text
            awaitingMicPermission = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            controller.startOrFollowUp(text, ::returnToSharedApp)
        }
    }

    private fun launchDictation() {
        dictating = true
        try {
            dictation.launch("你想在手机上做什么？")
        } catch (_: ActivityNotFoundException) {
            dictating = false
            toast("系统听写暂不可用。")
        }
    }

    private fun requireSessionNotification(): Boolean {
        if (LiveService.notificationsEnabled(this)) return true
        resumeOnHide = false
        if (host.controller.isSessionActive()) host.controller.endSession()
        toast(LiveService.NOTIFICATION_REQUIRED)
        return false
    }

    private fun returnToSharedApp() {
        if (isDestroyed || isFinishing) {
            host.controller.endSession()
            return
        }
        if (!requireSessionNotification()) return
        resumeOnHide = true
        if (!moveTaskToBack(true)) {
            resumeOnHide = false
            host.controller.endSession()
            toast("无法切换到目标应用，会话已结束。")
        }
    }

    /** A plain MAIN is how Android's accessibility page opens a service's own settings. The icon on the desktop adds LAUNCHER. */
    private fun opensSettings(intent: Intent?) =
        intent != null &&
            (intent.action == Intent.ACTION_MAIN && !intent.hasCategory(Intent.CATEGORY_LAUNCHER) || intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false))

    companion object {
        private const val PREVIEW = "你好，我是你的手机助手。会议改到周五下午三点，需要我提醒你吗？"
        private val SECOND_TAP_MS = android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 250L
        const val EXTRA_OPEN_SETTINGS = "org.agentos.agent.live.OPEN_SETTINGS"
    }
}
