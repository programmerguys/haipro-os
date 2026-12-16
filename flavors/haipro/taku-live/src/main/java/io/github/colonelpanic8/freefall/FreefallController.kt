package io.github.colonelpanic8.freefall

import android.Manifest
import android.content.Context
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.home.assistant.HaiProScreenService
import org.agentos.agent.home.assistant.TakuLiveApps
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.colonelpanic8.freefall.auth.ChatGptAccount
import io.github.colonelpanic8.freefall.auth.ChatGptAccountStore
import io.github.colonelpanic8.freefall.auth.ChatGptSignIn
import io.github.colonelpanic8.freefall.auth.SignInState
import io.github.colonelpanic8.freefall.auth.SubscriptionAccess
import io.github.colonelpanic8.freefall.data.FreefallSettings
import io.github.colonelpanic8.freefall.service.FreefallService
import io.github.colonelpanic8.freefall.service.LiveCue
import io.github.colonelpanic8.freefall.service.NotificationSnapshot
import io.github.colonelpanic8.freefall.service.SessionNotice
import io.github.colonelpanic8.freefall.skydive.AndroidSkydiveSession
import io.github.colonelpanic8.freefall.skydive.PhoneActionStep
import io.github.colonelpanic8.freefall.skydive.ScreenWebRtcFactory
import io.github.colonelpanic8.freefall.skydive.SessionOutcome
import io.github.colonelpanic8.freefall.skydive.SessionPhase
import io.github.colonelpanic8.freefall.skydive.SessionResult
import io.github.colonelpanic8.freefall.skydive.SkydiveAgent
import io.github.colonelpanic8.freefall.skydive.SkydiveSignaling
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SessionUiState(
    val active: Boolean = false,
    val phase: SessionPhase = SessionPhase.CONNECTING,
    val statusLine: String = "",
    val latestReply: String? = null,
    val steps: List<PhoneActionStep> = emptyList(),
    val effects: Int = 0,
    val micMuted: Boolean = false,
    val lastResult: SessionResult? = null,
    val errorBanner: String? = null,
)

class FreefallController(
    private val app: Context,
    val settings: FreefallSettings,
    val accountStore: ChatGptAccountStore,
    private val webRtcFactory: ScreenWebRtcFactory,
    val backgroundSince: StateFlow<Long?>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val signInHelper = ChatGptSignIn(save = accountStore::save)
    private var signInJob: Job? = null

    private val mutableSession = MutableStateFlow(SessionUiState())
    val sessionState: StateFlow<SessionUiState> = mutableSession.asStateFlow()

    /** The user has the screen service switched on. */
    private val mutableScreenReady = MutableStateFlow(false)
    val screenReady: StateFlow<Boolean> = mutableScreenReady.asStateFlow()

    val account: StateFlow<ChatGptAccount?> = accountStore.account
    val signInState: StateFlow<SignInState> = signInHelper.state

    private var activeJob: Job? = null
    private var activeAgent: SkydiveAgent? = null
    private var activeSession: AndroidSkydiveSession? = null
    val visibleMarkCount get() = activeSession?.markCount ?: 0
    val micSignal get() = activeSession?.hasMicSignal == true

    /** The session that already told the user to talk. Pausing and resuming it stays quiet. */
    private var cued: AndroidSkydiveSession? = null

    fun refreshScreenReady() {
        mutableScreenReady.value = HaiProScreenService.available()
    }

    /**
     * Loads what a start would otherwise wait for. It costs memory and records nothing. With [connect], for when a
     * session is likely soon, it also renews an expired sign-in and opens the connection to the service.
     */
    fun warmUp(connect: Boolean) {
        if (!accountStore.signedIn || mutableSession.value.active) return
        TakuLiveApps.prepare(app)
        val listening = microphoneProblem() == null
        scope.launch(Dispatchers.Default) { runCatching { webRtcFactory.warm(listening) } }
        if (!connect) return
        scope.launch(Dispatchers.IO) {
            SkydiveSignaling.openEarly()
            // The session itself reports a failure.
            runCatching { accountStore.current() }
        }
    }

    fun startSignIn() {
        if (signInJob?.isActive == true) return
        signInJob = scope.launch { signInHelper.run() }
    }

    fun cancelSignIn() {
        signInJob?.cancel()
        signInJob = null
        signInHelper.reset()
    }

    fun signOut() {
        cancelSignIn()
        endSession()
        accountStore.clear()
        // The consent was to spend this account's quota. The power button opens the assistant again.
        settings.setLongPressStartByUser(false)
    }

    fun clearErrorBanner() {
        mutableSession.value = mutableSession.value.copy(errorBanner = null)
    }

    /** Why a long press opened the panel instead of starting. */
    fun showProblem(message: String) {
        mutableSession.value = mutableSession.value.copy(errorBanner = message)
    }

    fun startOrFollowUp(
        prompt: String?,
        returnToSharedApp: () -> Unit,
    ) {
        val clean = prompt?.trim().orEmpty()
        val runningAgent = activeAgent
        if (runningAgent != null && mutableSession.value.active) {
            if (!SystemTakuLive.acceptingInput()) return
            if (clean.isNotEmpty()) {
                runningAgent.sendFollowUp(clean)
            }
            returnToSharedApp()
            return
        }
        if (!accountStore.signedIn) {
            mutableSession.value = mutableSession.value.copy(errorBanner = "请先登录 ChatGPT。")
            return
        }
        val blocked = SystemTakuLive.blocked(app)
        if (blocked != null || !HaiProScreenService.available() || activeJob?.isActive == true) {
            val message = when (blocked) {
                "DEVICE_LOCKED" -> "请先解锁手机。"
                "VOICE_BUSY" -> "请先结束其他语音会话。"
                else -> "请检查系统屏幕授权，或等待上次会话结束。"
            }
            refreshScreenReady()
            mutableSession.value = mutableSession.value.copy(errorBanner = message)
            return
        }
        val pressed = SystemClock.elapsedRealtime()
        warmUp(connect = true)
        SystemTakuLive.changed(true)
        mutableSession.value =
            SessionUiState(
                active = true,
                phase = SessionPhase.CONNECTING,
                statusLine = "正在连接 Taku Live…",
                micMuted = true,
            )
        activeJob =
            scope.launch {
                try {
                    val promoted = FreefallService.ensureStarted(app)
                    if (!promoted) {
                        mutableSession.value =
                            SessionUiState(
                                active = false,
                                errorBanner = "系统未允许后台运行 Taku Live。",
                            )
                        return@launch
                    }
                    val session = createSession()
                    val agent = SkydiveAgent(session)
                    activeSession = session
                    activeAgent = agent
                    returnToSharedApp()
                    var ready = false
                    val result =
                        agent.run(clean) { progress ->
                            if (!ready && progress.phase == SessionPhase.LISTENING) {
                                ready = true
                                Log.i("TakuLive", "ready ${SystemClock.elapsedRealtime() - pressed} ms after the start")
                            }
                            mutableSession.value =
                                mutableSession.value.copy(
                                    active = true,
                                    phase = progress.phase,
                                    statusLine = progress.statusLine,
                                    latestReply = progress.latestReply ?: mutableSession.value.latestReply,
                                    steps = progress.steps,
                                    effects = progress.effects,
                                )
                        }
                    mutableSession.value =
                        SessionUiState(
                            active = false,
                            latestReply = result.latestReply ?: mutableSession.value.latestReply,
                            steps = result.steps,
                            effects = result.effects,
                            lastResult = result,
                            errorBanner =
                                result.summary.takeIf {
                                    result.outcome == SessionOutcome.FAILED ||
                                        result.outcome == SessionOutcome.UNKNOWN
                                },
                        )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutableSession.value = SessionUiState(errorBanner = "无法启动 Taku Live，请检查屏幕授权和网络。")
                } finally {
                    tellFailedStart()
                    activeSession = null
                    activeAgent = null
                    activeJob = null
                    SystemTakuLive.changed(false)
                    SessionNotice.drop(app.getString(R.string.assistant_taku_live_starting))
                    mutableSession.value = mutableSession.value.copy(active = false)
                    FreefallService.stop(app)
                    refreshScreenReady()
                }
            }
    }

    /** With the panel out of sight, its banner cannot explain why nothing happened. */
    private fun tellFailedStart() {
        val reason = mutableSession.value.errorBanner ?: return
        val session = activeSession
        if ((session != null && session === cued) || TakuLiveHost.current?.panelVisible == true) return
        SessionNotice.show(app, reason, SessionNotice.LONG_MS)
    }

    private fun cueWhenHeard() {
        val session = activeSession ?: return
        if (session === cued) return
        cued = session
        scope.launch {
            val heard =
                LiveCue.await(
                    live = { activeSession === session && !mutableSession.value.micMuted },
                    signal = { session.hasMicSignal },
                )
            // Paused before it could be told: the resume tells it.
            if (heard == LiveCue.Heard.GONE && cued === session) cued = null
            LiveCue.show(app, heard)
        }
    }

    fun endSession() {
        SystemTakuLive.revokeScreen()
        activeSession?.pauseAudio()
        activeAgent?.cancel()
        if (activeAgent == null && mutableSession.value.active) {
            activeJob?.cancel()
            mutableSession.value = mutableSession.value.copy(active = false)
            FreefallService.stop(app)
        }
    }

    fun pauseAudio() { activeSession?.pauseAudio() }

    fun toggleMute() {
        activeSession?.toggleMute()
    }

    fun interruptSession(reason: String) {
        endSession()
        mutableSession.value = mutableSession.value.copy(active = false, errorBanner = reason)
    }

    fun isSessionActive(): Boolean = mutableSession.value.active

    fun wantsMicrophone(): Boolean = settings.current.liveMic && hasMicPermission() && mutableSession.value.active

    fun notificationSnapshot(): NotificationSnapshot {
        val state = mutableSession.value
        val paused = backgroundSince.value == null
        val title =
            when {
                paused -> "Taku Live · 已暂停"
                state.phase == SessionPhase.CONNECTING -> "Taku Live · 连接中"
                state.phase == SessionPhase.ACTING -> "Taku Live · 正在执行"
                state.micMuted -> "Taku Live · 已静音"
                else -> "Taku Live · 正在聆听"
            }
        val details =
            when {
                paused -> state.latestReply ?: "已暂停画面和语音共享。"
                else -> state.latestReply ?: state.statusLine.ifBlank { "正在与 Taku Live 共享屏幕。" }
            }
        return NotificationSnapshot(
            title = title,
            details = details,
            pausedInApp = paused,
            micMuted = state.micMuted,
            canToggleMic = settings.current.liveMic && hasMicPermission(),
        )
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun microphoneProblem(): String? =
        when {
            !settings.current.liveMic -> "麦克风已在设置里关闭。"
            !hasMicPermission() -> "请先允许使用麦克风。"
            FreefallService.microphoneRefused -> "系统不允许在后台使用麦克风。"
            else -> null
        }

    private fun createSession(): AndroidSkydiveSession {
        val current = settings.current
        val screen = HaiProScreenService.transport()
        val signaling =
            SkydiveSignaling(
                access = SubscriptionAccess(accountStore),
                effort = current.effort,
                replies = SkydiveSignaling.Replies.OVERLAY,
            )
        return AndroidSkydiveSession(
            context = app,
            factory = webRtcFactory,
            signaler = signaling,
            screen = screen,
            settings = settings,
            backgroundSince = backgroundSince,
            microphone = ::microphoneProblem,
            unavailable = {
                if (!accountStore.signedIn) "已退出 ChatGPT，会话结束。" else null
            },
            onMuteChanged = { muted ->
                mutableSession.value = mutableSession.value.copy(micMuted = muted)
                if (!muted) cueWhenHeard()
            },
        )
    }

}
