package org.agentos.agent.live.skydive

import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.widget.Toast
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.home.assistant.TakuLiveTasks
import org.agentos.agent.home.assistant.TakuLiveVoice
import org.agentos.agent.home.island.SystemIslandBridge
import org.agentos.agent.home.ui.assistant.WorkingGlowOverlay
import org.agentos.agent.live.control.CaptureRejected
import org.agentos.agent.live.control.FrameFence
import org.agentos.agent.live.control.ScreenBox
import org.agentos.agent.live.control.ScreenCommandRequest
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.control.ScreenTransport
import org.agentos.agent.live.data.LiveSettings
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.service.QuestionBubble
import org.agentos.agent.live.service.SessionNotice
import org.agentos.agent.live.skydive.overlay.SkydiveInkOverlay
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class AndroidSkydiveSession(
    context: Context,
    private val model: ModelBackend,
    private val screen: ScreenTransport,
    private val settings: LiveSettings,
    private val log: SessionLog,
    private val backgroundSince: StateFlow<Long?> = MutableStateFlow(0L),
    private val microphone: () -> String? = { "This session has no microphone." },
    private val unavailable: () -> String?,
    private val onMuteChanged: (Boolean) -> Unit = {},
) : SkydiveSession {
    private val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
    private val power = checkNotNull(context.getSystemService(PowerManager::class.java))
    private val app = context.applicationContext
    private val density = app.resources.displayMetrics.density

    private var inkOverlay: SkydiveInkOverlay? = null
    // The system overlay is shared with Home. Only release this session's request.
    private val glowOwner = Any()
    private var glow: WorkingGlowOverlay? = null

    @Volatile private var detail: ScreenDetail? = null
    @Volatile private lateinit var display: SkydiveDisplay
    @Volatile private lateinit var peer: ModelLink
    var markCount = 0
        private set
    /** What a recording of the session can hear. */
    val sound: SoundTap? get() = model.sound
    val hasMicSignal get() = model.level.hasSignal && frameFor != null && !isMicrophoneMuted
    // Decided once: the model is told at the start what this session can do.
    private val speech = settings.current.speech && TakuLiveVoice.unavailable(app) == null
    override val abilities get() = SkydiveAbilities(localActions = true, speech = speech)
    override val notices = Channel<String>(Channel.UNLIMITED)

    // Main thread.
    private var voice: TakuLiveVoice? = null
    private var tasks: TakuLiveTasks? = null
    private var lastSpoken = ""
    private var lastSpokenAt = 0L
    @Volatile private var userMuted = false

    @Volatile override var streamProblem: String? = null
        private set
    override val backend get() = "haipro"

    @Volatile private var silent: String? = null
    override val microphoneProblem
        get() =
            when {
                userMuted -> "Microphone muted"
                else -> silent ?: microphone() ?: "The microphone could not start.".takeIf { model.microphoneFailed }
            }
    override val events get() = peer.events

    val isMicrophoneMuted: Boolean get() = userMuted || microphoneProblem != null

    @Volatile private var cursor: ScreenPoint? = null

    @Volatile private var frameFor: Long? = null
    override val visibleSinceMillis: Long? get() =
        backgroundSince.value?.takeIf { it == frameFor }?.let { start ->
            screen.currentWindowSince?.let { maxOf(start, it) }
        }
    override val sharing get() = backgroundSince.value?.let { it == frameFor } == true
    override val overlayProblem get() = "画面暂停，暂时无法标注".takeIf { visibleSinceMillis == null }
    override val requiresFrameTime get() = true
    override val aimedWithinMs get() = model.aimedWithinMs

    override fun phoneTime(captured: Long) = peer.phoneTime(captured)

    @Volatile private var inputGeneration = 0L

    @Volatile private var sentGeneration = -1L
    override val frameAfterInput get() = sentGeneration == inputGeneration

    /** The last pictures that went to the model, oldest first. */
    private class Scene(
        val takenAt: Long,
        val number: Long,
        val outline: ScreenOutline?,
    )

    private val scenes = ArrayDeque<Scene>()

    /** Frame pixels to a physical pixel. */
    private val scale get() = display.width.toDouble() / display.screenWidth

    /** Where the phone has drawn marks that are still there. Main thread. */
    private val inked = mutableListOf<ScreenBox>()

    /** What the phone draws there itself must not count as a change of the app. */
    private fun drawing(
        points: List<ScreenPoint>,
        reachDp: Int,
    ): ScreenBox {
        val box = ScreenBox(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x } + 1, points.maxOf { it.y } + 1).grown((reachDp * density).roundToInt())
        screen.fence.drawing(box, DRAWN_MS)
        return box
    }

    private fun erased() {
        inked.forEach { screen.fence.drawing(it, DRAWN_MS) }
        inked.clear()
    }

    override val touches = Channel<Long>(Channel.CONFLATED)
    override val turns = Channel<ScreenTurn>(Channel.UNLIMITED)

    override fun takenOver() = peer.takenOver()

    override suspend fun showTakenOver() =
        withContext(Dispatchers.Main.immediate) { SessionNotice.show(app, "你在操作，我先停下。要继续就说一声。", SessionNotice.LONG_MS) }

    override val decisions = Channel<SkydiveDecision>(Channel.UNLIMITED)
    override val approvesInAdvance get() = settings.current.approveInAdvance

    override suspend fun ask(question: SkydiveQuestion): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val at = Point((question.at.x / scale).roundToInt(), (question.at.y / scale).roundToInt())
            QuestionBubble.show(app, question, at) { decisions.trySend(SkydiveDecision(question, it)) }
        }

    override suspend fun unask() = withContext(Dispatchers.Main.immediate) { QuestionBubble.hide() }

    override suspend fun late(
        captureMillis: Long,
        at: ScreenPoint,
    ): String? {
        val reports = screen.fence.reports
        val seen = synchronized(scenes) { scenes.lastOrNull { it.takenAt <= captureMillis } } ?: return null
        val cause = screen.fence.late(seen.number, at, scale)
        return refusal(if (cause == null || cause == FrameFence.Cause.CONTENT) moved(seen, at, cause) else cause, seen, at)
            .also { aim = if (it == null) Aim(seen, at, reports) else null }
    }

    /** What the next touch was decided on, and when that was checked. */
    private class Aim(
        val seen: Scene,
        val at: ScreenPoint,
        val reports: Long,
    )

    private var aim: Aim? = null
    private var lateInARow = 0

    /**
     * Another window comes to rest. A picture that never does would not be touched again, so after a few times the touch is
     * let through. Not when the app had said what is there, and does not say the same now.
     */
    private suspend fun refusal(
        cause: FrameFence.Cause?,
        seen: Scene,
        at: ScreenPoint,
    ): String? {
        if (cause == null) return null
        if (cause != FrameFence.Cause.WINDOW && ++lateInARow > MOST_LATE) {
            val then = seen.outline?.takeIf { it.at(at) != null }
            if (then == null || screen.outline(SECOND_LOOK_MS)?.still(at, then, exactly = true) == true) return null
        }
        return "${cause.words} after picture ${seen.number}, now it is ${screen.fence.generation}"
    }

    /** The finger is down. Pictures are no help here: they show the app's answer to the finger itself. */
    private suspend fun spoiled(aim: Aim): String? =
        refusal(screen.fence.disturbed(aim.reports, aim.at) ?: moved(aim.seen, aim.at, null, SECOND_LOOK_MS), aim.seen, aim.at)

    /**
     * What the app says about itself is newer than the last picture, and tells a video behind a button from a button that
     * moved. It does not help after a scroll: a row of the same buttons looks the same wherever it stops.
     */
    private suspend fun moved(
        seen: Scene,
        at: ScreenPoint,
        cause: FrameFence.Cause?,
        millis: Long = FIRST_LOOK_MS,
    ): FrameFence.Cause? {
        val then = seen.outline?.takeIf { it.at(at) != null } ?: return cause
        val still = screen.outline(millis)?.still(at, then) ?: return cause
        return FrameFence.Cause.CONTENT.takeUnless { still }
    }

    private data class Shown<T>(val value: T, val until: Long)

    @Volatile private var look: Shown<ScreenPoint>? = null
    @Volatile private var note: Shown<String>? = null

    private fun <T> Shown<T>?.live(): T? = this?.takeIf { SystemClock.elapsedRealtime() < it.until }?.value

    override fun look(at: ScreenPoint) {
        look = Shown(at, SystemClock.elapsedRealtime() + SHOWN_MS)
    }

    override fun note(text: String) {
        if (peer.note(text)) return
        note = Shown(text, SystemClock.elapsedRealtime() + SHOWN_MS)
    }

    private fun clearModelView() {
        look = null
        note = null
    }

    /** Main thread. */
    private fun applyMicrophone() {
        val listening = frameFor != null && microphoneProblem == null
        model.sound?.open = listening
        if (::peer.isInitialized) peer.listen(listening)
    }

    private fun voice(): TakuLiveVoice =
        voice ?: TakuLiveVoice(app, settings, model.sharesVoice, log::audible) { active ->
            // The phone must not hear its own voice: the model would take it for the user.
            model.gate.speaking = active
        }.also {
            voice = it
            val main = Handler(Looper.getMainLooper())
            model.gate.onInterrupt = { main.post { interruptSpeech(it) } }
        }

    private fun interruptSpeech(speaker: TakuLiveVoice) {
        // Only words the model may hear can interrupt it.
        if (voice !== speaker || !sharing || microphoneProblem != null) return
        if (speaker.interrupt()) Log.i("TakuLive", "speech: interrupted by the user")
    }

    override suspend fun speak(text: String): String? =
        withContext(Dispatchers.Main.immediate) {
            if (!speech) return@withContext "Speech is off."
            if (!sharing) return@withContext "Sharing is paused."
            val now = SystemClock.elapsedRealtime()
            // The model sometimes labels what it just said.
            if (text == lastSpoken && now - lastSpokenAt < REPEAT_MS) return@withContext null
            peer.beforeSpeech()
            voice().say(text).also { problem ->
                if (problem == null) {
                    log.spoke()
                    lastSpoken = text
                    lastSpokenAt = now
                }
            }
        }

    override suspend fun openApp(name: String) {
        withContext(Dispatchers.Main.immediate) {
            checkScreen()
            val host = screen.overlayHost() ?: throw SkydiveRejected("the screen is not shared right now")
            TakuLiveApps.open(host, name)?.let { throw SkydiveRejected(it) }
        }
        clearModelView()
        inputGeneration++
    }

    override suspend fun startTask(
        prompt: String,
        route: TaskRoute,
    ) {
        val island = withContext(Dispatchers.IO) { SystemIslandBridge.available(app) }
        withContext(Dispatchers.Main.immediate) {
            checkScreen()
            val link =
                tasks ?: TakuLiveTasks(app) { update -> notices.trySend("${SkydiveSession.BACKGROUND_AGENT} ${update.text}") }.also { tasks = it }
            link.send(prompt, route)?.let { throw SkydiveRejected(it) }
            // The user sees exactly what was handed over in their name: on the island, which stays away in landscape.
            if (island && app.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) return@withContext
            val to =
                when (route) {
                    TaskRoute.PHONE -> "已交给后台 Agent"
                    TaskRoute.SCREEN -> "已交给后台屏"
                    TaskRoute.CODEX -> "正在交给 Codex"
                }
            SessionNotice.show(app, "$to：$prompt", SessionNotice.LONG_MS)
        }
    }

    private fun showGlow() {
        if (Build.VERSION.SDK_INT < 33 || glow != null) return
        val overlay = WorkingGlowOverlay.get(app)
        glow = overlay
        overlay.request(glowOwner, true)
    }

    private fun hideOverlays() {
        glow?.release(glowOwner)
        glow = null
        if (Build.VERSION.SDK_INT >= 26) inkOverlay?.close()
        inkOverlay = null
        detail = null
    }

    fun pauseAudio() {
        hideOverlays()
        frameFor = null
        voice?.stop()
        applyMicrophone()
        onMuteChanged(true)
    }

    fun vibrating() = peer.vibrating()

    fun toggleMute() {
        if (silent != null) return
        userMuted = !userMuted
        val active = microphoneProblem == null && visibleSinceMillis != null && screen.overlayHost() != null
        applyMicrophone()
        onMuteChanged(!active)
    }

    private fun checkScreen() {
        unavailable()?.let { throw SkydiveFailure(it) }
        if (keyguard.isKeyguardLocked || !power.isInteractive) throw SkydiveFailure("请先解锁手机。")
    }

    override suspend fun connect(goal: String): SkydiveDisplay =
        withContext(Dispatchers.Default) {
            checkScreen()
            silent = microphone()
            if (goal.isBlank()) silent?.let { throw SkydiveFailure("$it 可输入文字发起会话。") }
            withContext(Dispatchers.Main.immediate) {
                // Both need seconds the first time: reading the app names, and starting the speech engine.
                TakuLiveApps.prepare(app)
                if (speech) voice()
            }
            // The first picture has to wait until the user's app is in front. The service only needs to know its size,
            // so the connection does not wait for it. Frames and sound still start after both, in [stream].
            coroutineScope {
                val started = SystemClock.elapsedRealtime()
                val picture =
                    async {
                        firstPicture().also { Log.i("TakuLive", "first picture after ${SystemClock.elapsedRealtime() - started} ms") }
                    }
                val expected = expectedDisplay()
                val connecting = async { open(goal, expected) }
                display = picture.await()
                if (display == expected) {
                    connecting.await()
                } else {
                    // The app in front turned the screen.
                    Log.i("TakuLive", "connecting again for another screen size")
                    connecting.cancelAndJoin()
                    peer.close()
                    open(goal, display)
                }
            }
            checkScreen()
            display
        }

    private suspend fun open(
        goal: String,
        size: SkydiveDisplay,
    ) {
        peer = model.link(listening = silent == null, log)
        peer.connect(goal, size, abilities)
    }

    @Suppress("DEPRECATION") // The replacement needs API 30 and a window.
    private fun expectedDisplay(): SkydiveDisplay {
        val size = Point()
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        return ScreenFrame.display(size.x, size.y)
    }

    /** A panel resume or a window transition can invalidate an in-flight screenshot. */
    private suspend fun firstPicture(): SkydiveDisplay {
        var failures = 0
        while (true) {
            val epoch = backgroundSince.filterNotNull().first()
            try {
                val seen = screen.capture().use { it.display }
                if (backgroundSince.value == epoch) return seen
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (backgroundSince.value != epoch) continue
                if (e is CaptureRejected && !e.secure && failures++ == 0) {
                    delay(425)
                    continue
                }
                throw SkydiveFailure("无法读取主屏。请检查系统屏幕授权，或返回可共享的应用。")
            }
        }
    }

    override suspend fun stream(): Unit =
        withContext(Dispatchers.Default) {
            var video = ScreenVideo(display)
            withContext(Dispatchers.Main.immediate) { screen.watch {} }
            val pauses =
                launch(Dispatchers.Main.immediate) {
                    backgroundSince.collect { background ->
                        if (background == null) {
                            pauseAudio()
                        }
                    }
                }
            var blindSince: Long? = null
            try {
                while (isActive) {
                    val background = backgroundSince.value ?: backgroundSince.filterNotNull().first()
                    val generation = inputGeneration
                    val started = SystemClock.elapsedRealtime()
                    val takenAt = System.currentTimeMillis()
                    checkScreen()
                    val looking = look.live()
                    val frame =
                        try {
                            screen.capture(looking?.let { ModelView.region(display, it) }, described = peer.wantsOutline)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: CaptureRejected) {
                            if (backgroundSince.value != background) {
                                blindSince = null
                                continue
                            }
                            if (error.secure) throw SkydiveFailure("此应用不允许共享画面。")
                            // A window that opens or a phone that turns spoils every picture until it is done.
                            val since = blindSince ?: started.also { blindSince = it }
                            if (started - since > BLIND_MS) throw SkydiveFailure("系统一直无法提供画面。")
                            frameFor = null
                            delay(400)
                            continue
                        } catch (_: Exception) {
                            if (backgroundSince.value != background) continue
                            throw SkydiveFailure("无法继续读取主屏，会话已停止。")
                        }
                    blindSince = null
                    frame.use {
                        currentCoroutineContext().ensureActive()
                        checkScreen()
                        if (it.display != display) {
                            turned(it.display, takenAt)
                            video.close()
                            video = ScreenVideo(it.display)
                        }
                        if (backgroundSince.value == background && inputGeneration == generation) {
                            val closeUp = it.closeUp?.let { image -> looking?.to(image) }
                            val (cells, columns) = it.cells()
                            val number = screen.fence.pictured(takenAt, it.begun, cells, columns, scale)
                            log.captured(takenAt, it.tookMs, number, it.describedMs)
                            synchronized(scenes) {
                                scenes.addLast(Scene(takenAt, number, it.outline))
                                if (scenes.size > SCENES) scenes.removeFirst()
                            }
                            peer.scene(number, it.outline)
                            detail = video.send(it.bitmap, cursor.takeIf { model.showsPointer }, closeUp, note.live(), takenAt, peer)
                            screen.submitted()
                            sentGeneration = generation
                            updateStream(background, started)
                        }
                    }
                    val period = 420L
                    delay(period - (SystemClock.elapsedRealtime() - started))
                }
            } finally {
                pauses.cancel()
                video.close()
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    screen.close()
                    hideOverlays()
                }
            }
        }

    /** Everything that was measured on the screen before is void, the session is not. The next picture has the new size. */
    private suspend fun turned(
        next: SkydiveDisplay,
        takenAt: Long,
    ) {
        Log.i("TakuLive", "the screen is now ${next.screenWidth} x ${next.screenHeight}")
        withContext(Dispatchers.Main.immediate) {
            if (Build.VERSION.SDK_INT >= 26) inkOverlay?.close()
            inkOverlay = null
            inked.clear()
            display = next
        }
        detail = null
        cursor = null
        aim = null
        clearModelView()
        synchronized(scenes) { scenes.clear() }
        inputGeneration++
        turns.trySend(ScreenTurn(next, takenAt, peer.turned(next)))
    }

    override fun send(event: String) = peer.send(event)

    private var sampleAt = 0L
    private var warnAfter = 0L
    private var microphoneIssue: String? = null

    private suspend fun updateStream(
        background: Long,
        now: Long,
    ) {
        val resuming = frameFor != background
        val previousIssue = microphoneIssue
        if (resuming || now >= sampleAt) {
            sampleAt = now + 2_000
            peer.sampleMedia()
            microphoneIssue = microphoneProblem
        }
        val problem = microphoneIssue
        val changed = resuming || previousIssue != problem
        if (changed) warnAfter = now + 5_000
        val stats = peer.mediaStats?.takeIf { now >= warnAfter }
        val warning = stats?.problem(problem == null, model.level.hasSignal)
        if (!changed && streamProblem == warning) return
        withContext(Dispatchers.Main.immediate) {
            if (backgroundSince.value != background || screen.overlayHost() == null) return@withContext
            val liveProblem = microphoneProblem
            microphoneIssue = liveProblem
            frameFor = background
            streamProblem = warning
            applyMicrophone()
            onMuteChanged(liveProblem != null)
            // A live screen can also be shared in text-only or muted mode.
            if (resuming) showGlow()
        }
    }

    private fun ensureInkOverlay(): SkydiveInkOverlay? {
        if (Build.VERSION.SDK_INT < 26 || overlayProblem != null) return null
        val existing = inkOverlay
        if (existing != null) return existing
        return SkydiveInkOverlay(
            context = screen.overlayHost() ?: return null,
            display = display,
            detail = { detail },
        ).also {
            it.setMarksVisible(settings.current.showInk)
            inkOverlay = it
        }
    }

    override suspend fun showStopReason(reason: String) {
        withContext(Dispatchers.Main.immediate) {
            if (backgroundSince.value != null) Toast.makeText(app, reason, Toast.LENGTH_LONG).show()
        }
    }

    override suspend fun showInput(visual: InputVisual) {
        withContext(Dispatchers.Main.immediate) {
            if (Build.VERSION.SDK_INT < 26 || overlayProblem != null || screen.overlayHost() == null) return@withContext
            if (visual is InputVisual.Swipe) {
                val distPx = hypot((visual.end.x - visual.start.x).toDouble(), (visual.end.y - visual.start.y).toDouble())
                if (distPx > 24.0 * density) {
                    inkOverlay?.fadeAndClearMarks()
                    erased()
                }
            } else if (visual is InputVisual.Pinch) {
                inkOverlay?.fadeAndClearMarks()
                erased()
            }
            if (settings.current.tapFeedback) {
                drawing(visual.points, FEEDBACK_DP)
                ensureInkOverlay()?.showInput(visual)
            }
        }
    }

    override suspend fun draw(ink: SkydiveInk): String? =
        withContext(Dispatchers.Main.immediate) {
            if (ink == SkydiveInk.Clear) {
                if (Build.VERSION.SDK_INT >= 26) inkOverlay?.apply(ink)
                erased()
                return@withContext null
            }
            overlayProblem?.let { return@withContext it }
            if (Build.VERSION.SDK_INT < 26) return@withContext "当前系统不支持标注"
            checkScreen()
            val layer = ensureInkOverlay() ?: return@withContext "当前屏幕无法显示标注"
            if (layer.apply(ink)) {
                if (ink is SkydiveInk.Mark) {
                    val points = ink.points.map { ScreenPoint((it.x / scale).roundToInt(), (it.y / scale).roundToInt()) }
                    if (points.isNotEmpty()) inked += drawing(points, if (ink.label == null) STROKE_DP else LABEL_DP)
                }
                markCount++
                null
            } else "当前屏幕无法显示标注"
        }

    override fun moveCursor(
        x: Int,
        y: Int,
    ) {
        cursor = ScreenPoint(x, y)
    }

    override suspend fun perform(command: ScreenCommandRequest) {
        checkScreen()
        if (!peer.connected) throw SkydiveDisconnected()
        try {
            val aimed = aim
            aim = null
            screen.command(command) { aimed?.let { spoiled(it) } }
            if (aimed != null) lateInARow = 0
        } finally {
            if (screen.typedSecret) log.typedSecret()
        }
        clearModelView()
        inputGeneration++
    }

    override suspend fun close() {
        withContext(Dispatchers.Main.immediate) {
            QuestionBubble.hide()
            pauseAudio()
            voice?.close()
            voice = null
            model.gate.speaking = false
            model.gate.onInterrupt = {}
            tasks?.close()
            tasks = null
        }
        withContext(Dispatchers.Default) {
            if (::peer.isInitialized) peer.close()
        }
    }

    private companion object {
        /** Long enough for the model to read the next few frames. */
        const val SHOWN_MS = 8_000L
        const val REPEAT_MS = 10_000L

        /** How long the phone's own drawings take to appear or to fade, and how far they reach. A label looks for a free spot. */
        const val DRAWN_MS = 1_200L
        const val FEEDBACK_DP = 48
        const val STROKE_DP = 16
        const val LABEL_DP = 300

        /** Touches refused one after the other because something moved. */
        const val MOST_LATE = 2

        /** For an app to describe itself, before a touch and while the finger is down. */
        const val BLIND_MS = 5_000L
        const val FIRST_LOOK_MS = 400L
        const val SECOND_LOOK_MS = 100L

        /** More than the model may be late. */
        const val SCENES = 16
    }
}

private class ScreenVideo(
    private val display: SkydiveDisplay,
) {
    private val image = createBitmap(display.width, display.height)
    private val canvas = Canvas(image)
    private val rgba = ByteBuffer.allocateDirect(image.byteCount)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val modelView = ModelView(display)

    fun send(
        bitmap: Bitmap,
        pointer: ScreenPoint?,
        closeUp: Pair<ScreenPoint, Bitmap>?,
        note: String?,
        takenAt: Long,
        peer: ModelLink,
    ): ScreenDetail {
        canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, image.width, image.height), null)
        pointer?.let {
            paint.color = Color.BLACK
            paint.strokeWidth = 4f
            canvas.drawCircle(it.x.toFloat(), it.y.toFloat(), 7f, paint)
            paint.color = Color.WHITE
            paint.strokeWidth = 2f
            canvas.drawCircle(it.x.toFloat(), it.y.toFloat(), 7f, paint)
        }
        modelView.draw(canvas, closeUp, note)
        rgba.clear()
        image.copyPixelsToBuffer(rgba)
        rgba.rewind()
        val buffer = JavaI420Buffer.allocate(image.width, image.height)
        val frame = VideoFrame(buffer, 0, System.nanoTime())
        try {
            YuvHelper.ABGRToI420(
                rgba,
                image.rowBytes,
                buffer.dataY,
                buffer.strideY,
                buffer.dataU,
                buffer.strideU,
                buffer.dataV,
                buffer.strideV,
                image.width,
                image.height,
            )
            peer.frame(frame, image, takenAt, closeUp != null)
            return ScreenDetail(display, buffer.dataY, buffer.strideY)
        } finally {
            frame.release()
        }
    }

    fun close() = image.recycle()
}
