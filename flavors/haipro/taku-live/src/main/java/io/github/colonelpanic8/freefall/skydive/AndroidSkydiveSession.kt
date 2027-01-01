package io.github.colonelpanic8.freefall.skydive

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.github.colonelpanic8.freefall.data.FreefallSettings
import io.github.colonelpanic8.freefall.service.SessionNotice
import io.github.colonelpanic8.freefall.skydive.overlay.SkydiveInkOverlay
import kotlin.math.hypot
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.widget.Toast
import androidx.core.graphics.createBitmap
import io.github.colonelpanic8.freefall.control.CaptureRejected
import io.github.colonelpanic8.freefall.control.ScreenCommandRequest
import io.github.colonelpanic8.freefall.control.ScreenPoint
import io.github.colonelpanic8.freefall.control.ScreenTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.home.assistant.TakuLiveTasks
import org.agentos.agent.home.assistant.TakuLiveVoice
import org.agentos.agent.home.ui.assistant.WorkingGlowOverlay
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.nio.ByteBuffer

internal class AndroidSkydiveSession(
    context: Context,
    private val factory: ScreenWebRtcFactory,
    private val signaler: SkydiveSignaler,
    private val screen: ScreenTransport,
    private val settings: FreefallSettings,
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
    private lateinit var display: SkydiveDisplay
    @Volatile private lateinit var peer: SkydivePeer
    var markCount = 0
        private set
    val hasMicSignal get() = factory.screenLevel.hasSignal && frameFor != null && !isMicrophoneMuted
    // Decided once: the model is told at the start what this session can do.
    private val speech = settings.current.speech && TakuLiveVoice.unavailable(app) == null
    override val abilities get() = SkydiveAbilities(localActions = true, speech = speech)
    override val notices = Channel<String>(Channel.UNLIMITED)

    // Main thread.
    private var voice: TakuLiveVoice? = null
    private var tasks: TakuLiveTasks? = null
    private val studioScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var studioJob: Job? = null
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
                else -> silent ?: microphone() ?: "The microphone could not start.".takeIf { factory.screenMicrophoneFailed }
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

    @Volatile private var inputGeneration = 0L

    @Volatile private var sentGeneration = -1L
    override val frameAfterInput get() = sentGeneration == inputGeneration

    private data class Shown<T>(val value: T, val until: Long)

    @Volatile private var look: Shown<ScreenPoint>? = null
    @Volatile private var note: Shown<String>? = null

    private fun <T> Shown<T>?.live(): T? = this?.takeIf { SystemClock.elapsedRealtime() < it.until }?.value

    override fun look(at: ScreenPoint) {
        look = Shown(at, SystemClock.elapsedRealtime() + SHOWN_MS)
    }

    override fun note(text: String) {
        note = Shown(text, SystemClock.elapsedRealtime() + SHOWN_MS)
    }

    private fun clearModelView() {
        look = null
        note = null
    }

    /** Main thread. */
    private fun applyMicrophone() {
        if (::peer.isInitialized) peer.listen(frameFor != null && microphoneProblem == null)
    }

    private fun voice(): TakuLiveVoice =
        voice ?: TakuLiveVoice(app, settings) { active ->
            // The phone must not hear its own voice: the model would take it for the user.
            factory.speechGate.speaking = active
        }.also {
            voice = it
            val main = Handler(Looper.getMainLooper())
            factory.speechGate.onInterrupt = { main.post { interruptSpeech(it) } }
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
            voice().say(text).also { problem ->
                if (problem == null) {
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

    private fun studioActive(): Boolean =
        studioScope.isActive && sharing && !isMicrophoneMuted && !keyguard.isKeyguardLocked &&
            power.isInteractive && ::peer.isInitialized && peer.connected

    @Suppress("DEPRECATION")
    private suspend fun studioCall(method: String, args: String?): JsonObject? =
        withContext(Dispatchers.IO) {
            val authority = "ai.taku.connect.live"
            try {
                if (app.packageManager.resolveContentProvider(authority, 0)?.packageName != "ai.taku.connect") {
                    return@withContext null
                }
                currentCoroutineContext().ensureActive()
                val result = app.contentResolver.call(Uri.parse("content://$authority"), method, args, null)
                    ?.getString("result") ?: return@withContext null
                if (result.length > 8192) return@withContext null
                Json.parseToJsonElement(result) as? JsonObject
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

    override suspend fun startScene(text: String) {
        withContext(Dispatchers.Main.immediate) {
            checkScreen()
            if (!studioActive()) throw SkydiveRejected("A live voice request with screen sharing is required.")
            if (studioJob?.isActive == true) throw SkydiveRejected("A studio request is pending. Do not retry.")
            studioJob = studioScope.launch {
                val receipt = LiveStudioRoute(::studioActive, ::studioCall).run(text)
                if (studioActive()) {
                    // Never feed untrusted provider text, IDs, or scene contents back into Live.
                    SessionNotice.show(app, receipt.notice, SessionNotice.LONG_MS)
                    notices.trySend("[Taku Live Studio] " + receipt.message)
                }
            }
        }
    }

    override suspend fun startTask(prompt: String) {
        withContext(Dispatchers.Main.immediate) {
            checkScreen()
            val link =
                tasks ?: TakuLiveTasks(app) { update -> notices.trySend("[Background agent] ${update.text}") }.also { tasks = it }
            link.send(prompt)?.let { throw SkydiveRejected(it) }
            // The user sees exactly what was handed over in their name.
            SessionNotice.show(app, "已交给后台 Agent：$prompt", SessionNotice.LONG_MS)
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
        studioJob?.cancel()
        hideOverlays()
        frameFor = null
        voice?.stop()
        applyMicrophone()
        onMuteChanged(true)
    }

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
        peer = SkydivePeer(if (silent == null) factory.listeningScreenFactory else factory.screenFactory)
        peer.connect(signaler, goal, size, abilities)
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
            val video = ScreenVideo(display)
            val pauses =
                launch(Dispatchers.Main.immediate) {
                    backgroundSince.collect { background ->
                        if (background == null) {
                            pauseAudio()
                        }
                    }
                }
            var missedFrame = false
            try {
                while (isActive) {
                    val background = backgroundSince.value ?: backgroundSince.filterNotNull().first()
                    val generation = inputGeneration
                    val started = SystemClock.elapsedRealtime()
                    checkScreen()
                    val looking = look.live()
                    val frame =
                        try {
                            screen.capture(looking?.let { ModelView.region(display, it) })
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: CaptureRejected) {
                            if (backgroundSince.value != background) {
                                missedFrame = false
                                continue
                            }
                            if (error.secure) throw SkydiveFailure("此应用不允许共享画面。")
                            if (missedFrame) throw SkydiveFailure("系统连续两次无法获取画面。")
                            missedFrame = true
                            frameFor = null
                            delay(400)
                            continue
                        } catch (_: Exception) {
                            if (backgroundSince.value != background) continue
                            throw SkydiveFailure("无法继续读取主屏，会话已停止。")
                        }
                    missedFrame = false
                    frame.use {
                        currentCoroutineContext().ensureActive()
                        checkScreen()
                        if (it.display != display) throw SkydiveFailure("显示尺寸已改变，请重新开始会话。")
                        if (backgroundSince.value == background && inputGeneration == generation) {
                            val closeUp = it.closeUp?.let { image -> looking?.to(image) }
                            detail = video.send(it.bitmap, cursor, closeUp, note.live(), peer)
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
                withContext(NonCancellable + Dispatchers.Main.immediate) { hideOverlays() }
            }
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
        val warning = stats?.problem(problem == null, factory.screenLevel.hasSignal)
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
                }
            } else if (visual is InputVisual.Pinch) {
                inkOverlay?.fadeAndClearMarks()
            }
            if (settings.current.tapFeedback) {
                ensureInkOverlay()?.showInput(visual)
            }
        }
    }

    override suspend fun draw(ink: SkydiveInk): String? =
        withContext(Dispatchers.Main.immediate) {
            if (ink == SkydiveInk.Clear) {
                if (Build.VERSION.SDK_INT >= 26) inkOverlay?.apply(ink)
                return@withContext null
            }
            overlayProblem?.let { return@withContext it }
            if (Build.VERSION.SDK_INT < 26) return@withContext "当前系统不支持标注"
            checkScreen()
            val layer = ensureInkOverlay() ?: return@withContext "当前屏幕无法显示标注"
            if (layer.apply(ink)) {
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
        screen.command(command)
        clearModelView()
        inputGeneration++
    }

    override suspend fun close() {
        withContext(Dispatchers.Main.immediate) {
            pauseAudio()
            voice?.close()
            voice = null
            factory.speechGate.speaking = false
            factory.speechGate.onInterrupt = {}
            studioScope.cancel()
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
        peer: SkydivePeer,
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
            peer.frame(frame)
            return ScreenDetail(display, buffer.dataY, buffer.strideY)
        } finally {
            frame.release()
        }
    }

    fun close() = image.recycle()
}
