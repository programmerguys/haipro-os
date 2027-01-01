package org.agentos.agent.live.skydive

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.agentos.agent.home.panels.PinnedWidget
import org.agentos.agent.home.panels.PinnedWidgetAssetStore
import org.agentos.agent.home.panels.PinnedWidgetsStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure on-device widget engine running directly inside TakuAgent (zero Mac mini, zero ADB, zero VPS).
 *
 * Flow:
 * 1. Captures a clean unoccluded full-res Bitmap via HaiProScreenService and encodes ONE 1280px JPEG (q75).
 * 2. Directly streams DeepSeek V4.1 Flash (`https://api.deepseek.com/chat/completions`) for Stage 1
 *    transparent HTML5 + 8×8 dot-matrix icon generation WITH that screenshot attached (silently
 *    degrading to text-only if capture is unavailable).
 * 3. Starts `org.haipro.liveos.floatqa` via `FloatBridgeProvider` and connects over local abstract
 *    `LocalSocket` (`FastLane`) to push `-3` icon, `-2` HTML5, and `-4` cutout patches.
 * 4. Reuses the exact same 1280px JPEG for Stage 2 vision bbox lookup + Android native `Bitmap`
 *    cropping (280px q80), then promptly recycles the raw `Bitmap`.
 * 5. Handles `selection`, `html_ready`, `html_next`, `pin`, `unpin`, and `error` events locally,
 *    persisting pinned cards into `PinnedWidgetAssetStore` + `PinnedWidgetsStore` for offline reopen.
 */
internal object OnDeviceWidgetEngine {
    private const val TAG = "OnDeviceWidgetEngine"
    private const val FLOAT_BRIDGE_AUTHORITY = "org.haipro.liveos.floatqa.bridge"
    private val FLOAT_BRIDGE_URI: Uri = Uri.parse("content://$FLOAT_BRIDGE_AUTHORITY")
    private const val HTML_GUIDE_ASSET = "widget/html-widget.md"
    private const val SCREEN_CAPTURE_TIMEOUT_MS = 1_500L
    private const val VISION_TIMEOUT_MS = 15_000L
    private const val JSON_MEDIA = "application/json; charset=utf-8"

    private val mutex = Mutex()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var active: ActiveSession? = null
    @Volatile private var lastSummary: JSONObject? = null
    @Volatile private var lastUpdateSummary: JSONObject? = null
    @Volatile private var cachedGuide: String? = null

    private val streamHttp by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val visionHttp by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private class LocalFastLaneClient(
        private val peerFd: ParcelFileDescriptor,
        private val onEvent: (JSONObject) -> Unit,
        private val onClosed: (String) -> Unit,
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        private val writeLock = Any()
        private var output: OutputStream? = null
        private var readerThread: Thread? = null
        val ready = CompletableDeferred<Boolean>()

        fun start() {
            output = FileOutputStream(peerFd.fileDescriptor)
            readerThread = Thread({
                var reason = "EOF"
                try {
                    BufferedReader(InputStreamReader(FileInputStream(peerFd.fileDescriptor), StandardCharsets.UTF_8)).use { br ->
                        while (!closed.get()) {
                            val line = br.readLine() ?: break
                            if (line.isBlank()) continue
                            val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            if (event.optString("type") == "ready") ready.complete(true)
                            onEvent(event)
                        }
                    }
                } catch (e: IOException) {
                    reason = e.javaClass.simpleName
                } catch (e: RuntimeException) {
                    reason = e.javaClass.simpleName
                } finally {
                    if (!ready.isCompleted) ready.complete(false)
                    close()
                    onClosed(reason)
                }
            }, "OnDeviceFastLaneReader").apply {
                isDaemon = true
                start()
            }
        }

        fun sendRaw(bytes: ByteArray): Boolean {
            if (closed.get()) return false
            return synchronized(writeLock) {
                val out = output ?: return@synchronized false
                try {
                    out.write(bytes)
                    out.flush()
                    true
                } catch (e: IOException) {
                    Log.w(TAG, "FastLane write failed: ${e.javaClass.simpleName}")
                    false
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            output = null
            runCatching { peerFd.close() }
            readerThread?.interrupt()
        }
    }

    private class ActiveSession(
        val id: String,
        val cardId: String,
        val label: String,
        val request: String,
        val actionViews: Boolean,
        val source: String,
        val scope: CoroutineScope,
        val appContext: Context,
        val config: DeepSeekWidgetConfig?,
        val initialPinned: Boolean,
    ) {
        @Volatile var lane: LocalFastLaneClient? = null
        @Volatile var state: String = "arming"
        @Volatile var turn: Int = 0
        @Volatile var htmlSource: String? = null
        @Volatile var iconMatrix: String? = null
        @Volatile var slotImages: SlotImagesPayload? = null
        @Volatile var slotImagesTurn: Int = 0
        @Volatile var pinnedId: String? = null
        @Volatile var currentTexts: List<String> = listOf("HTML5 互动工具")
        @Volatile var lastTimings: JSONObject? = null
        @Volatile var lastStage2Timings: JSONObject? = null
        @Volatile var lastError: String? = null
        @Volatile var stopped: Boolean = false
        val startedAtMs: Long = System.currentTimeMillis()
        val generationSeq = AtomicInteger(0)
        val turnCounter = AtomicInteger(0)
        val screenLock = Any()
        val messages: MutableList<JSONObject> = java.util.Collections.synchronizedList(ArrayList())
        val htmlReadyWaiters = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        val slotImagesWaiters = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
        val activeCalls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
        val rawScreenRef = AtomicReference<Bitmap?>(null)
        val visionJpegRef = AtomicReference<ByteArray?>(null)
        @Volatile var screenCaptureMs: Long? = null
        @Volatile var visionPrepMs: Long? = null
        @Volatile var visionJpegBytes: Int = 0
        @Volatile var stage1HasScreenshot: Boolean = false
        val closed = AtomicBoolean(false)
        @Volatile var job: Job? = null

        fun htmlReadyKey(slot: Int, turn: Int, sha: String): String = "$slot:$turn:$sha"

        fun cancelInFlightCalls() {
            val pendingCalls = ArrayList(activeCalls)
            activeCalls.clear()
            pendingCalls.forEach { call -> runCatching { call.cancel() } }
            val prevJob = job
            job = null
            prevJob?.cancel()
        }

        fun recycleScreen() {
            synchronized(screenLock) {
                visionJpegRef.set(null)
                val bmp = rawScreenRef.getAndSet(null) ?: return
                if (!bmp.isRecycled) {
                    runCatching { bmp.recycle() }
                }
            }
        }

        fun shutdown(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            stopped = true
            state = "closed"
            if (lastError == null && reason != "EOF" && reason != "STOP" && reason != "REPLACED") {
                lastError = reason
            }
            generationSeq.incrementAndGet()
            recycleScreen()
            cancelInFlightCalls()
            htmlReadyWaiters.values.forEach { it.cancel() }
            htmlReadyWaiters.clear()
            slotImagesWaiters.values.forEach { it.cancel() }
            slotImagesWaiters.clear()
            runCatching { lane?.close() }
            lane = null
            scope.cancel()
            lastSummary = statusObject()
        }

        fun statusObject(): JSONObject =
            JSONObject()
                .put("sessionId", id)
                .put("cardId", cardId)
                .put("label", label)
                .put("source", source)
                .put("state", state)
                .put("turn", turn)
                .put("hasIcon", !iconMatrix.isNullOrBlank())
                .put("iconMatrix", iconMatrix ?: "")
                .put("htmlBytes", htmlSource?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0)
                .put("slotImagesCount", slotImages?.images?.size ?: 0)
                .put("screenCaptureMs", screenCaptureMs ?: JSONObject.NULL)
                .put("visionPrepMs", visionPrepMs ?: JSONObject.NULL)
                .put("visionJpegBytes", visionJpegBytes)
                .put("stage1HasScreenshot", stage1HasScreenshot)
                .put("lastTimings", lastTimings ?: JSONObject.NULL)
                .put("stage2Timings", lastStage2Timings ?: JSONObject.NULL)
                .put("lastError", lastError ?: "")
                .put("startedAt", startedAtMs)
    }

    fun isActive(): Boolean = active?.let { !it.stopped } == true

    fun statusJson(): JSONObject {
        val cur = active
        return JSONObject()
            .put("activeSession", cur?.statusObject() ?: JSONObject.NULL)
            .put("lastSummary", lastSummary ?: JSONObject.NULL)
            .put("lastUpdate", lastUpdateSummary ?: JSONObject.NULL)
    }

    suspend fun place(
        context: Context,
        spec: SkydiveWidgetSpec,
        screenCapture: (suspend () -> Bitmap?)? = null,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val config = OnDeviceWidgetConfig.load(app)
            ?: throw SkydiveRejected("手机端 DeepSeek 配置未找到（files/${OnDeviceWidgetConfig.FILE_NAME}）")
        if (!config.enabled) {
            throw SkydiveRejected("手机端 DeepSeek 直连已禁用")
        }
        val sessionId = UUID.randomUUID().toString().replace("-", "").take(12)
        val cardId = "pin-$sessionId"

        mutex.withLock {
            stopActiveLocked(app, "REPLACED")
            val session = ActiveSession(
                id = sessionId,
                cardId = cardId,
                label = spec.label,
                request = spec.request,
                actionViews = spec.actionViews,
                source = "on-device",
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                appContext = app,
                config = config,
                initialPinned = false,
            )
            active = session

            // 1) Capture clean unoccluded screen BEFORE showing floatqa pill, and encode ONE 1280px JPEG (q75)
            //    to pass directly into Stage 1 (multimodal) and reuse in Stage 2 (vision bbox lookup).
            val guide = loadHtmlGuide(app)
            session.messages.add(JSONObject().put("role", "system").put("content", guide))

            val captureStart = SystemClock.elapsedRealtime()
            val captured = if (screenCapture != null) {
                withTimeoutOrNull(SCREEN_CAPTURE_TIMEOUT_MS) {
                    runCatching { screenCapture() }.getOrNull()
                }
            } else {
                null
            }
            if (captured != null) {
                val sw = runCatching { OnDeviceBitmapProcessor.toSoftwareBitmap(captured) }.getOrNull()
                session.rawScreenRef.set(sw)
                session.screenCaptureMs = SystemClock.elapsedRealtime() - captureStart
                if (sw != null && !sw.isRecycled) {
                    val prep = runCatching { OnDeviceBitmapProcessor.prepareVisionJpeg(sw) }.getOrNull()
                    if (prep != null) {
                        session.visionJpegRef.set(prep.jpegBytes)
                        session.visionPrepMs = prep.prepMs
                        session.visionJpegBytes = prep.jpegBytes.size
                        Log.i(
                            TAG,
                            "[$sessionId] clean screen captured in ${session.screenCaptureMs}ms (${sw.width}x${sw.height}), " +
                                "jpeg ${prep.width}x${prep.height} ${prep.jpegBytes.size}B in ${prep.prepMs}ms",
                        )
                    } else {
                        Log.w(TAG, "[$sessionId] clean screen captured in ${session.screenCaptureMs}ms, jpeg prep failed (falling back to text-only Stage 1)")
                    }
                } else {
                    Log.i(TAG, "[$sessionId] clean screen software copy unavailable (${session.screenCaptureMs}ms)")
                }
            } else {
                session.screenCaptureMs = SystemClock.elapsedRealtime() - captureStart
                Log.i(TAG, "[$sessionId] clean screen capture unavailable (${session.screenCaptureMs}ms), degrading to text-only Stage 1")
            }

            // Kick off Stage 1 DeepSeek HTML5 eager prefetch WITH the screenshot in parallel with floatqa startup.
            val stage1Seq = session.generationSeq.incrementAndGet()
            val stage1Turn = session.turnCounter.incrementAndGet()
            val stage1Deferred = session.scope.async {
                generateHtmlTurn(session, config, nextTurn = stage1Turn, clickedLabel = null, mySeq = stage1Seq)
            }

            // 2) Launch floatqa + trigger pill + connect local abstract FastLane socket.
            val trigger = buildTriggerJson(
                cardId = cardId,
                sessionId = sessionId,
                label = spec.label,
                request = spec.request,
                actionViews = spec.actionViews,
                x = spec.x,
                y = spec.y,
                bg = spec.bg,
                fg = spec.fg,
                shape = spec.shape,
                pinned = false,
                autoOpen = false,
                iconMatrix = null,
            )
            val lane = try {
                startAndConnectFloat(app, session, trigger)
            } catch (e: Exception) {
                stage1Deferred.cancel()
                session.shutdown("FLOAT_START_FAILED")
                if (active === session) active = null
                throw SkydiveRejected(e.message ?: "无法启动 LiveFloat 悬浮服务")
            }
            session.lane = lane
            session.state = "pill_ready"
            Log.i(TAG, "[$sessionId] pill ready label=${spec.label} (on-device, zero Mac mini)")

            // 3) Background coroutine completes Stage 1 push + Stage 2 vision bbox + Bitmap crop.
            session.job = session.scope.launch {
                try {
                    val stage1 = stage1Deferred.await()
                    if (session.stopped || session.generationSeq.get() != stage1Seq) return@launch
                    pushStage1AndDispatchStage2(session, config, stage1, fromPinnedCache = false, mySeq = stage1Seq)
                } catch (_: CancellationException) {
                    // Do not recycle screen on update cancellation; only shutdown() frees it.
                } catch (e: Exception) {
                    if (session.generationSeq.get() == stage1Seq) {
                        session.lastError = e.message ?: e.javaClass.simpleName
                        Log.w(TAG, "[$sessionId] stage1 failed: ${session.lastError}")
                    }
                }
            }
            "已在本机直连生成悬浮工具卡「${spec.label}」，请点开胶囊查看。"
        }
    }

    suspend fun reopenPinned(
        context: Context,
        widget: PinnedWidget,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val asset = PinnedWidgetAssetStore.get(app).load(widget.id)
        if (asset == null) {
            // If legacy pin has no cached HTML snapshot, regenerate directly on-device if configured.
            val config = OnDeviceWidgetConfig.load(app)
                ?: throw SkydiveRejected("该旧卡片暂无本地离线快照，且未配置手机端 DeepSeek API Key")
            if (!config.enabled) throw SkydiveRejected("手机端直连已禁用，且该卡片无本地快照")
            val spec = SkydiveWidgetSpec(
                label = widget.title.take(10).ifBlank { "工具卡" },
                x = 0.5,
                y = 0.22,
                request = widget.request.ifBlank { "重新生成工具卡：${widget.title}" },
                actionViews = widget.actionViews,
            )
            return@withContext place(app, spec, screenCapture = null)
        }

        val config = OnDeviceWidgetConfig.load(app)
        val sessionId = UUID.randomUUID().toString().replace("-", "").take(12)
        val icon = OnDeviceWidgetProtocol.normalizeIconMatrix(asset.iconMatrix)
            ?: OnDeviceWidgetProtocol.normalizeIconMatrix(widget.iconMatrix)

        mutex.withLock {
            stopActiveLocked(app, "REPLACED")
            val session = ActiveSession(
                id = sessionId,
                cardId = asset.id,
                label = asset.title.take(10).ifBlank { widget.title.take(10) },
                request = asset.request.ifBlank { widget.request },
                actionViews = asset.actionViews,
                source = "panel-pin-offline",
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                appContext = app,
                config = config,
                initialPinned = true,
            )
            session.iconMatrix = icon
            session.htmlSource = asset.html
            session.slotImages = asset.slotImages
            session.slotImagesTurn = 1
            session.turnCounter.set(1)
            session.pinnedId = asset.id
            session.currentTexts = asset.texts.ifEmpty { listOf("HTML5 互动工具") }
            active = session

            val guide = loadHtmlGuide(app)
            session.messages.add(JSONObject().put("role", "system").put("content", guide))
            session.messages.add(
                JSONObject().put("role", "user").put(
                    "content",
                    OnDeviceWidgetProtocol.buildHtmlTurnPrompt(1, null, session.label, session.request),
                ),
            )
            session.messages.add(JSONObject().put("role", "assistant").put("content", asset.html))

            val trigger = buildTriggerJson(
                cardId = asset.id,
                sessionId = sessionId,
                label = session.label,
                request = session.request,
                actionViews = asset.actionViews,
                x = 0.5,
                y = 0.22,
                bg = "#1B1B1B",
                fg = "#FFFFFF",
                shape = "pill",
                pinned = true,
                autoOpen = true,
                iconMatrix = icon,
            )
            val lane = try {
                startAndConnectFloat(app, session, trigger)
            } catch (e: Exception) {
                session.shutdown("FLOAT_START_FAILED")
                if (active === session) active = null
                throw SkydiveRejected(e.message ?: "无法启动 LiveFloat 悬浮服务")
            }
            session.lane = lane
            session.state = "opening"

            val slots = OnDeviceWidgetProtocol.extractHtmlSlots(asset.html)
            val htmlBytes = asset.html.toByteArray(StandardCharsets.UTF_8).size
            val stage1 = Stage1Result(
                turn = 1,
                html = asset.html,
                iconMatrix = icon,
                slots = slots,
                timings = JSONObject()
                    .put("turn", 1)
                    .put("engine", "html")
                    .put("model", "offline-pin-cache")
                    .put("ttftMs", 0)
                    .put("streamMs", 0)
                    .put("totalMs", 0)
                    .put("bytes", htmlBytes)
                    .put("hasIcon", !icon.isNullOrBlank())
                    .put("slotCount", slots.size),
            )
            val reopenSeq = session.generationSeq.incrementAndGet()
            session.job = session.scope.launch {
                try {
                    pushStage1AndDispatchStage2(session, config, stage1, fromPinnedCache = true, mySeq = reopenSeq)
                    Log.i(TAG, "[$sessionId] offline pin reopened id=${asset.id} htmlBytes=$htmlBytes cachedImages=${asset.slotImages?.images?.size ?: 0}")
                } catch (_: CancellationException) {
                } catch (e: Exception) {
                    session.lastError = e.message ?: e.javaClass.simpleName
                    Log.w(TAG, "[$sessionId] offline pin restore failed: ${session.lastError}")
                }
            }
            "已离线打开工具卡：${asset.title}"
        }
    }

    /**
     * In-place hot update for `@taku update_widget`:
     * - Scene A: Matches the active floating pill/card (opened or not) -> cancels any in-flight call,
     *   reuses `session.messages` prefix for DeepSeek Prefix Cache, streams updated HTML/icon, pushes
     *   `-3`/`-2`/`-4` over the existing `FastLane` without closing/re-popping the window, and syncs
     *   Pin stores if pinned.
     * - Scene B: Explicit `target` does not match active session -> looks up `PinnedWidgetsStore`,
     *   updates HTML/icon silently in the background, writes back to `PinnedWidgetAssetStore` +
     *   `PinnedWidgetsStore` without popping any overlay window.
     * - Scene C: No active session and no `target` -> gracefully falls back to `place()`. Unmatched
     *   `target` returns a clear Chinese message without crashing.
     */
    suspend fun update(
        context: Context,
        target: String?,
        request: String,
        screenCapture: (suspend () -> Bitmap?)? = null,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanTarget = target?.trim()?.takeIf { it.isNotEmpty() }
        val cleanRequest = request.trim()
        if (cleanRequest.isEmpty()) {
            throw SkydiveRejected("修改要求不能为空")
        }

        // Decide routing atomically under mutex, then release mutex before network streaming.
        var matchedActive: ActiveSession? = null
        var activeConfig: DeepSeekWidgetConfig? = null
        var activeSeq = 0
        var activeNextTurn = 0
        var fallbackToPlace = false

        mutex.withLock {
            val cur = active
            if (cur != null && !cur.stopped && OnDeviceWidgetProtocol.matchesActiveWidget(cleanTarget, cur.cardId, cur.label)) {
                val cfg = cur.config ?: OnDeviceWidgetConfig.load(app)
                    ?: throw SkydiveRejected("手机端 DeepSeek 配置未找到（files/${OnDeviceWidgetConfig.FILE_NAME}）")
                if (!cfg.enabled) throw SkydiveRejected("手机端 DeepSeek 直连已禁用")
                activeSeq = cur.generationSeq.incrementAndGet()
                cur.cancelInFlightCalls()
                activeNextTurn = maxOf(cur.turn, cur.turnCounter.get()) + 1
                cur.turnCounter.set(activeNextTurn)
                cur.state = "updating"
                matchedActive = cur
                activeConfig = cfg
            } else if ((cur == null || cur.stopped) && cleanTarget == null) {
                fallbackToPlace = true
            }
        }

        // Scene A: non-blocking in-place hot update on active session with immediate loading transition & streaming preview.
        if (matchedActive != null && activeConfig != null) {
            return@withContext startAsyncActiveUpdate(app, matchedActive!!, activeConfig!!, activeSeq, activeNextTurn, cleanRequest)
        }

        // Scene C1: no active session & no target -> fall back to place().
        if (fallbackToPlace) {
            val fallbackSpec = SkydiveWidgetSpec(
                label = cleanRequest.take(6).ifBlank { "工具卡" },
                x = 0.5,
                y = 0.22,
                request = cleanRequest,
            )
            val msg = place(app, fallbackSpec, screenCapture)
            lastUpdateSummary = JSONObject()
                .put("scene", "fallback_place")
                .put("label", fallbackSpec.label)
                .put("windowRecreated", false)
                .put("updatedAt", System.currentTimeMillis())
            return@withContext msg
        }

        // Scene B / C2: lookup pinned card by target.
        val needle = requireNotNull(cleanTarget)
        val pinnedList = PinnedWidgetsStore.get(app).widgets.value
        val candidates = pinnedList.map { PinnedMatchCandidate(id = it.id, title = it.title, updatedAt = it.updatedAt) }
        val matchIdx = OnDeviceWidgetProtocol.findMatchingPinnedIndex(candidates, needle)
        if (matchIdx == null) {
            lastUpdateSummary = JSONObject()
                .put("scene", "not_found")
                .put("target", needle)
                .put("updatedAt", System.currentTimeMillis())
            return@withContext "未找到名为『$needle』的卡片"
        }
        val widget = pinnedList[matchIdx]
        return@withContext updatePinnedInBackground(app, widget, cleanRequest)
    }

    private fun startAsyncActiveUpdate(
        app: Context,
        session: ActiveSession,
        config: DeepSeekWidgetConfig,
        mySeq: Int,
        nextTurn: Int,
        cleanRequest: String,
    ): String {
        val lane = session.lane ?: throw SkydiveRejected("当前卡片连接已断开，无法原地更新")
        val hint = cleanRequest.replace(Regex("\\s+"), " ").take(26)
        // Immediately notify LiveFloat to show the transitional loading state before network starts.
        lane.sendRaw(
            OnDeviceWidgetProtocol.encodeUpdateStatusFrame(
                slot = 0,
                turn = nextTurn,
                state = "updating",
                message = "正在更新：$hint",
                chars = 0,
            ),
        )
        session.job = session.scope.launch {
            try {
                updateActiveSession(app, session, config, mySeq, nextTurn, cleanRequest)
            } catch (_: CancellationException) {
                // Superseded by a newer update or session close.
            } catch (e: Exception) {
                if (!session.stopped && session.generationSeq.get() == mySeq) {
                    val errMsg = e.message ?: e.javaClass.simpleName
                    session.lastError = errMsg
                    session.state = if (session.htmlSource != null) "ready" else "pill_ready"
                    Log.w(TAG, "[${session.id}] async active update failed: $errMsg")
                    lane.sendRaw(
                        OnDeviceWidgetProtocol.encodeUpdateStatusFrame(
                            slot = 0,
                            turn = nextTurn,
                            state = "error",
                            message = "更新失败，保留原卡片",
                            chars = 0,
                        ),
                    )
                }
            }
        }
        return "已向「${session.label}」发出更新需求，卡片已进入更新过渡态并开始流式渲染。"
    }

    private suspend fun updateActiveSession(
        app: Context,
        session: ActiveSession,
        config: DeepSeekWidgetConfig,
        mySeq: Int,
        nextTurn: Int,
        cleanRequest: String,
    ): String {
        val t0 = SystemClock.elapsedRealtime()
        val lane = session.lane ?: throw SkydiveRejected("当前卡片连接已断开，无法原地更新")
        val wasOpen = session.state == "ready" || session.state == "opening" || session.state == "generating" || session.state == "updating"
        val prevIcon = session.iconMatrix
        val prevSlotImages = session.slotImages?.images.orEmpty()
        val hint = cleanRequest.replace(Regex("\\s+"), " ").take(26)

        val rawSnapshot = synchronized(session.messages) { ArrayList(session.messages) }
        val (prefixMsgs, hasPrevAssistant) = OnDeviceWidgetProtocol.trimTrailingCancelledUser(rawSnapshot)
        val workingMsgs = ArrayList<JSONObject>(prefixMsgs.size + 2)
        if (prefixMsgs.isEmpty()) {
            workingMsgs.add(JSONObject().put("role", "system").put("content", loadHtmlGuide(app)))
        } else {
            workingMsgs.addAll(prefixMsgs)
        }
        val prevHtml = session.htmlSource
        val hasPrevHtml = hasPrevAssistant || !prevHtml.isNullOrBlank()
        if (!hasPrevAssistant && !prevHtml.isNullOrBlank()) {
            workingMsgs.add(
                JSONObject().put("role", "user").put(
                    "content",
                    OnDeviceWidgetProtocol.buildHtmlTurnPrompt(1, null, session.label, session.request, hasScreenshot = false),
                ),
            )
            workingMsgs.add(JSONObject().put("role", "assistant").put("content", prevHtml))
        }
        val updatePrompt = OnDeviceWidgetProtocol.buildHtmlUpdatePrompt(
            request = cleanRequest,
            label = session.label,
            hasPreviousHtml = hasPrevHtml,
        )
        workingMsgs.add(JSONObject().put("role", "user").put("content", updatePrompt))

        var lastProgressAt = 0L
        var lastPreviewLen = 0
        val result = try {
            generateHtmlWithRepair(
                logId = session.id,
                config = config,
                activeCalls = session.activeCalls,
                isCancelled = { session.stopped || session.generationSeq.get() != mySeq },
                workingMessages = workingMsgs,
                turn = nextTurn,
                hasScreenshotInPrefix = session.stage1HasScreenshot,
                screenCaptureMs = session.screenCaptureMs,
                visionPrepMs = session.visionPrepMs,
                startedAtMs = t0,
                onStreamChunk = { accumulated ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastProgressAt >= 280L && !session.stopped && session.generationSeq.get() == mySeq) {
                        lastProgressAt = now
                        val preview =
                            if (accumulated.length - lastPreviewLen >= 320) {
                                OnDeviceWidgetProtocol.buildStreamingPreviewHtml(accumulated)?.also {
                                    lastPreviewLen = accumulated.length
                                }
                            } else {
                                null
                            }
                        lane.sendRaw(
                            OnDeviceWidgetProtocol.encodeUpdateStatusFrame(
                                slot = 0,
                                turn = nextTurn,
                                state = "streaming",
                                message = "流式生成中：$hint",
                                chars = accumulated.length,
                                previewHtml = preview,
                            ),
                        )
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (session.generationSeq.get() == mySeq) {
                session.lastError = e.message ?: e.javaClass.simpleName
                session.state = if (session.htmlSource != null) "ready" else "pill_ready"
            }
            throw SkydiveRejected("原地更新失败：${e.message ?: e.javaClass.simpleName}")
        }

        if (session.stopped || session.generationSeq.get() != mySeq) {
            throw CancellationException("Active update superseded")
        }

        // Commit updated message history atomically for future prefix cache reuse.
        synchronized(session.messages) {
            session.messages.clear()
            session.messages.addAll(workingMsgs)
        }

        val (reusableImages, slotsToCrop) = OnDeviceWidgetProtocol.computeIncrementalSlots(result.slots, prevSlotImages)
        val effectiveIcon = result.iconMatrix ?: prevIcon
        val keptOldIcon = result.iconMatrix == null && !prevIcon.isNullOrBlank()
        val finalResult = result.copy(
            timings = result.timings
                .put("scene", "active")
                .put("windowRecreated", false)
                .put("keptOldIcon", keptOldIcon)
                .put("reusedSlotCount", reusableImages.size)
                .put("pendingCropSlotCount", slotsToCrop.size),
        )

        // Push icon (-3, only if newly emitted) & new HTML (-2) directly over the live FastLane!
        session.turn = nextTurn
        session.htmlSource = finalResult.html
        if (finalResult.iconMatrix != null) {
            session.iconMatrix = finalResult.iconMatrix
            OnDeviceWidgetProtocol.encodeIconFrame(0, finalResult.iconMatrix)?.let { lane.sendRaw(it) }
        }
        val (shaHex, htmlFrame) = OnDeviceWidgetProtocol.encodeHtmlFrame(0, nextTurn, finalResult.html)
        val mountedDeferred = CompletableDeferred<JSONObject>()
        val waiterKey = session.htmlReadyKey(0, nextTurn, shaHex)
        session.htmlReadyWaiters[waiterKey] = mountedDeferred
        if (!lane.sendRaw(htmlFrame)) {
            session.htmlReadyWaiters.remove(waiterKey)
            throw SkydiveRejected("推送新版 HTML 帧失败")
        }
        session.lastTimings = finalResult.timings
        session.state = "ready"

        val initialUpdatedSlots = if (reusableImages.isNotEmpty() || slotsToCrop.isNotEmpty()) {
            SlotImagesPayload(reusableImages, slotsToCrop.map { it.id })
        } else {
            null
        }
        session.slotImages = initialUpdatedSlots
        session.slotImagesTurn = nextTurn

        val pinnedId = resolvePinnedId(app, session)
        if (pinnedId != null) {
            syncPinnedCard(
                app = app,
                id = pinnedId,
                title = session.label,
                request = session.request,
                html = finalResult.html,
                iconMatrix = effectiveIcon,
                slotImages = initialUpdatedSlots,
                texts = session.currentTexts,
                actionViews = session.actionViews,
                sessionId = session.id,
                turn = nextTurn,
            )
        }

        val summary = JSONObject()
            .put("scene", "active")
            .put("cardId", session.cardId)
            .put("label", session.label)
            .put("pinnedId", pinnedId ?: JSONObject.NULL)
            .put("turn", nextTurn)
            .put("wasOpen", wasOpen)
            .put("windowRecreated", false)
            .put("htmlBytes", finalResult.timings.optInt("bytes"))
            .put("ttftMs", finalResult.timings.opt("ttftMs"))
            .put("streamMs", finalResult.timings.optLong("streamMs"))
            .put("totalMs", finalResult.timings.optLong("totalMs"))
            .put("cacheHitTokens", finalResult.timings.opt("cacheHitTokens"))
            .put("cacheMissTokens", finalResult.timings.opt("cacheMissTokens"))
            .put("completionTokens", finalResult.timings.opt("completionTokens"))
            .put("hasNewIcon", finalResult.iconMatrix != null)
            .put("keptOldIcon", keptOldIcon)
            .put("reusedSlotCount", reusableImages.size)
            .put("pendingCropSlotCount", slotsToCrop.size)
            .put("updatedAt", System.currentTimeMillis())
        lastUpdateSummary = summary
        Log.i(TAG, "[${session.id}] active update pushed $summary")

        // Background Stage 2 patch: restore existing slot images immediately, then incrementally crop new slots if raw bitmap is still alive.
        if (finalResult.slots.isNotEmpty()) {
            session.job = session.scope.launch {
                try {
                    val mounted = withTimeoutOrNull(15_000L) { mountedDeferred.await() }
                    if (session.stopped || session.generationSeq.get() != mySeq || session.turn != nextTurn) return@launch

                    val currentImages = LinkedHashMap<String, String>(reusableImages)
                    if (currentImages.isNotEmpty()) {
                        val restorePayload = OnDeviceWidgetProtocol.sanitizeSlotImagesPayload(
                            SlotImagesPayload(currentImages, slotsToCrop.map { it.id }).toJson(),
                        )
                        if (restorePayload != null) {
                            OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, nextTurn, restorePayload)?.let { encoded ->
                                lane.sendRaw(encoded.second)
                            }
                        }
                    }

                    var croppedCount = 0
                    val missingFinal = LinkedHashSet<String>()
                    if (slotsToCrop.isNotEmpty()) {
                        val rawBitmap = synchronized(session.screenLock) {
                            session.rawScreenRef.get()?.takeIf { !it.isRecycled }
                        }
                        if (rawBitmap != null && !rawBitmap.isRecycled) {
                            val reusePrefix = session.stage1HasScreenshot && session.messages.isNotEmpty()
                            val vis = if (reusePrefix) {
                                val snap = synchronized(session.messages) { ArrayList(session.messages) }
                                callDeepSeekVisionBoxes(
                                    session = session,
                                    config = config,
                                    visionJpeg = null,
                                    slots = slotsToCrop,
                                    sessionMessages = snap,
                                )
                            } else {
                                val jpeg = session.visionJpegRef.get()
                                    ?: synchronized(session.screenLock) {
                                        if (!rawBitmap.isRecycled) runCatching { OnDeviceBitmapProcessor.prepareVisionJpeg(rawBitmap).jpegBytes }.getOrNull() else null
                                    }
                                if (jpeg != null) {
                                    callDeepSeekVisionBoxes(
                                        session = session,
                                        config = config,
                                        visionJpeg = jpeg,
                                        slots = slotsToCrop,
                                        sessionMessages = null,
                                    )
                                } else {
                                    null
                                }
                            }
                            if (vis != null && !session.stopped && session.generationSeq.get() == mySeq) {
                                missingFinal.addAll(vis.missing)
                                if (vis.found.isNotEmpty()) {
                                    val cropped = synchronized(session.screenLock) {
                                        if (!rawBitmap.isRecycled) OnDeviceBitmapProcessor.cropSlots(rawBitmap, vis.found) else null
                                    }
                                    if (cropped != null) {
                                        currentImages.putAll(cropped.images)
                                        croppedCount = cropped.images.size
                                        missingFinal.addAll(cropped.missing)
                                    }
                                }
                            } else {
                                missingFinal.addAll(slotsToCrop.map { it.id })
                            }
                        } else {
                            missingFinal.addAll(slotsToCrop.map { it.id })
                        }
                    }

                    if (session.stopped || session.generationSeq.get() != mySeq || session.turn != nextTurn) return@launch
                    val finalMissing = finalResult.slots.map { it.id }.filter { missingFinal.contains(it) || !currentImages.containsKey(it) }
                    val finalPayload = OnDeviceWidgetProtocol.sanitizeSlotImagesPayload(
                        SlotImagesPayload(currentImages, finalMissing).toJson(),
                    )
                    if (finalPayload != null && (croppedCount > 0 || (currentImages.isEmpty() && finalMissing.isNotEmpty()))) {
                        OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, nextTurn, finalPayload)?.let { encoded ->
                            lane.sendRaw(encoded.second)
                        }
                    }
                    session.slotImages = finalPayload
                    session.slotImagesTurn = nextTurn
                    if (pinnedId != null) {
                        syncPinnedCard(
                            app = app,
                            id = pinnedId,
                            title = session.label,
                            request = session.request,
                            html = finalResult.html,
                            iconMatrix = session.iconMatrix,
                            slotImages = finalPayload,
                            texts = session.currentTexts,
                            actionViews = session.actionViews,
                            sessionId = session.id,
                            turn = nextTurn,
                        )
                    }
                    val s2 = JSONObject()
                        .put("turn", nextTurn)
                        .put("source", "in-place-update")
                        .put("reusedCount", reusableImages.size)
                        .put("croppedCount", croppedCount)
                        .put("missingIds", JSONArray(finalMissing))
                        .put("htmlReadyY", mounted?.optInt("bodyY", 0) ?: 0)
                    session.lastStage2Timings = s2
                    Log.i(TAG, "[${session.id}] active update stage2 $s2")
                } catch (_: CancellationException) {
                } catch (e: Exception) {
                    Log.w(TAG, "[${session.id}] active update stage2 warn: ${e.message}")
                }
            }
        }

        val hitHint = finalResult.timings.opt("cacheHitTokens")
        return "已原地更新卡片「${session.label}」（${finalResult.timings.optLong("totalMs")}ms，缓存命中=$hitHint）。"
    }

    private suspend fun updatePinnedInBackground(
        app: Context,
        widget: PinnedWidget,
        cleanRequest: String,
    ): String {
        val config = OnDeviceWidgetConfig.load(app)
            ?: throw SkydiveRejected("手机端 DeepSeek 配置未找到（files/${OnDeviceWidgetConfig.FILE_NAME}）")
        if (!config.enabled) throw SkydiveRejected("手机端 DeepSeek 直连已禁用")

        val t0 = SystemClock.elapsedRealtime()
        val asset = PinnedWidgetAssetStore.get(app).load(widget.id)
        val guide = loadHtmlGuide(app)
        val label = (asset?.title ?: widget.title).take(10).ifBlank { "工具卡" }
        val baseRequest = asset?.request?.ifBlank { widget.request } ?: widget.request
        val oldIcon = OnDeviceWidgetProtocol.normalizeIconMatrix(asset?.iconMatrix)
            ?: OnDeviceWidgetProtocol.normalizeIconMatrix(widget.iconMatrix)
        val nextTurn = maxOf(widget.turn, asset?.turn ?: 1) + 1

        val workingMsgs = ArrayList<JSONObject>()
        workingMsgs.add(JSONObject().put("role", "system").put("content", guide))
        if (asset != null && asset.html.isNotBlank()) {
            workingMsgs.add(
                JSONObject().put("role", "user").put(
                    "content",
                    OnDeviceWidgetProtocol.buildHtmlTurnPrompt(1, null, label, baseRequest, hasScreenshot = false),
                ),
            )
            workingMsgs.add(JSONObject().put("role", "assistant").put("content", asset.html))
            workingMsgs.add(
                JSONObject().put("role", "user").put(
                    "content",
                    OnDeviceWidgetProtocol.buildHtmlUpdatePrompt(cleanRequest, label, hasPreviousHtml = true),
                ),
            )
        } else {
            val summaryText = widget.texts.joinToString("；").take(240)
            val fallbackReq = buildString {
                if (baseRequest.isNotBlank()) append(baseRequest).append("\n")
                if (summaryText.isNotBlank()) append("原卡片信息：").append(summaryText).append("\n")
                append("修改要求：").append(cleanRequest)
            }
            workingMsgs.add(
                JSONObject().put("role", "user").put(
                    "content",
                    OnDeviceWidgetProtocol.buildHtmlTurnPrompt(1, null, label, fallbackReq, hasScreenshot = false),
                ),
            )
        }

        val bgCalls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
        val result = try {
            generateHtmlWithRepair(
                logId = "pin:${widget.id}",
                config = config,
                activeCalls = bgCalls,
                isCancelled = { false },
                workingMessages = workingMsgs,
                turn = nextTurn,
                hasScreenshotInPrefix = false,
                screenCaptureMs = null,
                visionPrepMs = null,
                startedAtMs = t0,
            )
        } catch (e: Exception) {
            throw SkydiveRejected("后台更新卡片「${widget.title}」失败：${e.message ?: e.javaClass.simpleName}")
        }

        val effectiveIcon = result.iconMatrix ?: oldIcon
        val keptOldIcon = result.iconMatrix == null && !oldIcon.isNullOrBlank()
        val preservedSlots = asset?.slotImages
        val texts = asset?.texts?.takeIf { it.isNotEmpty() } ?: widget.texts.ifEmpty { listOf("HTML5 互动工具") }
        val sessionId = asset?.sessionId?.ifBlank { widget.sessionId } ?: widget.sessionId

        syncPinnedCard(
            app = app,
            id = widget.id,
            title = widget.title,
            request = baseRequest,
            html = result.html,
            iconMatrix = effectiveIcon,
            slotImages = preservedSlots,
            texts = texts,
            actionViews = asset?.actionViews ?: widget.actionViews,
            sessionId = sessionId,
            turn = nextTurn,
        )

        val summary = JSONObject()
            .put("scene", "pinned")
            .put("cardId", widget.id)
            .put("title", widget.title)
            .put("turn", nextTurn)
            .put("hadExistingAsset", asset != null && asset.html.isNotBlank())
            .put("windowRecreated", false)
            .put("popupShown", false)
            .put("htmlBytes", result.timings.optInt("bytes"))
            .put("ttftMs", result.timings.opt("ttftMs"))
            .put("streamMs", result.timings.optLong("streamMs"))
            .put("totalMs", result.timings.optLong("totalMs"))
            .put("cacheHitTokens", result.timings.opt("cacheHitTokens"))
            .put("cacheMissTokens", result.timings.opt("cacheMissTokens"))
            .put("completionTokens", result.timings.opt("completionTokens"))
            .put("hasNewIcon", result.iconMatrix != null)
            .put("keptOldIcon", keptOldIcon)
            .put("preservedSlotCount", preservedSlots?.images?.size ?: 0)
            .put("updatedAt", System.currentTimeMillis())
        lastUpdateSummary = summary
        Log.i(TAG, "[pin:${widget.id}] background pinned update saved $summary")
        return "已在后台原地更新卡片「${widget.title}」，点开即可查看新版。"
    }

    private fun resolvePinnedId(app: Context, session: ActiveSession): String? {
        session.pinnedId?.let { return it }
        if (session.initialPinned) {
            session.pinnedId = session.cardId
            return session.cardId
        }
        val hit = PinnedWidgetsStore.get(app).widgets.value.firstOrNull { it.id == session.cardId }
        if (hit != null) {
            session.pinnedId = hit.id
            return hit.id
        }
        return null
    }

    private fun syncPinnedCard(
        app: Context,
        id: String,
        title: String,
        request: String,
        html: String,
        iconMatrix: String?,
        slotImages: SlotImagesPayload?,
        texts: List<String>,
        actionViews: Boolean,
        sessionId: String,
        turn: Int,
    ) {
        val now = System.currentTimeMillis()
        val normalizedIcon = OnDeviceWidgetProtocol.normalizeIconMatrix(iconMatrix)
        val savedAsset = PinnedWidgetAssetStore.get(app).save(
            PinnedWidgetAsset(
                id = id,
                title = title,
                request = request,
                engine = "html",
                html = html,
                iconMatrix = normalizedIcon,
                slotImages = slotImages,
                texts = texts,
                actionViews = actionViews,
                sessionId = sessionId,
                turn = turn.coerceAtLeast(1),
                updatedAt = now,
            ),
        )
        val meta = JSONObject()
            .put("id", id)
            .put("title", title.take(40))
            .put("request", request.take(2000))
            .put("sessionId", sessionId.take(64))
            .put("engine", "html")
            .put("actionViews", actionViews)
            .put("turn", turn.coerceAtLeast(1))
            .put("texts", JSONArray(texts))
            .put("updatedAt", now)
        if (normalizedIcon != null) meta.put("iconMatrix", normalizedIcon)
        PinnedWidgetsStore.get(app).upsert(meta)
        Log.i(
            TAG,
            "[pin:$id] synced assetSaved=$savedAsset htmlBytes=${html.toByteArray(StandardCharsets.UTF_8).size} " +
                "turn=$turn slots=${slotImages?.images?.size ?: 0}",
        )
    }

    suspend fun clear(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        mutex.withLock {
            stopActiveLocked(app, "STOP")
        }
        "Floating widget card and pill cleared completely."
    }

    /**
     * Generates and caches an offline HTML5 asset for a legacy pinned card directly in the background
     * (without popping any floating window) so the Panels board can immediately render it live inline.
     */
    suspend fun hydratePinnedAsset(
        context: Context,
        widget: PinnedWidget,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val existing = PinnedWidgetAssetStore.get(app).load(widget.id)
        if (existing != null && existing.html.isNotBlank()) {
            return@withContext "已就绪：${widget.title}"
        }
        val req = widget.request.ifBlank { "制作与「${widget.title}」匹配的紧凑可交互 HTML5 工具卡" }
        updatePinnedInBackground(app, widget, req)
    }

    private fun stopActiveLocked(app: Context, reason: String) {
        val prev = active
        active = null
        prev?.shutdown(reason)
        callFloatBridge(app, "stop", null)
    }

    private fun buildTriggerJson(
        cardId: String,
        sessionId: String,
        label: String,
        request: String,
        actionViews: Boolean,
        x: Double,
        y: Double,
        bg: String,
        fg: String,
        shape: String,
        pinned: Boolean,
        autoOpen: Boolean,
        iconMatrix: String?,
    ): JSONObject {
        val widget = JSONObject()
            .put("id", cardId)
            .put("sessionId", sessionId)
            .put("label", label.take(10))
            .put("request", request.take(1000))
            .put("actionViews", actionViews)
            .put("engine", "html")
            .put("pinned", pinned)
            .put("autoOpen", autoOpen)
            .put("x", x)
            .put("y", y)
            .put("bg", bg)
            .put("fg", fg)
            .put("shape", shape)
        OnDeviceWidgetProtocol.normalizeIconMatrix(iconMatrix)?.let { widget.put("iconMatrix", it) }
        return JSONObject().put("widgets", JSONArray().put(widget))
    }

    private fun callFloatBridge(
        app: Context,
        method: String,
        arg: String?,
        extras: Bundle? = null,
    ): JSONObject {
        val bundle = runCatching {
            app.contentResolver.call(FLOAT_BRIDGE_URI, method, arg, extras)
        }.getOrElse { e ->
            throw SkydiveRejected("无法连接 LiveFloat (${e.javaClass.simpleName})")
        } ?: throw SkydiveRejected("LiveFloat 未安装或未暴露控制入口")
        val raw = bundle.getString("result") ?: throw SkydiveRejected("LiveFloat 返回空结果")
        return JSONObject(raw)
    }

    private suspend fun startAndConnectFloat(
        app: Context,
        session: ActiveSession,
        trigger: JSONObject,
    ): LocalFastLaneClient {
        val pair = ParcelFileDescriptor.createSocketPair()
        val clientFd = pair[0]
        val serverFd = pair[1]
        val startArg = JSONObject()
            .put("restart", true)
            .put("trigger", trigger)
            .toString()
        val resp = try {
            val extras = Bundle().apply { putParcelable("peerSocket", serverFd) }
            callFloatBridge(app, "start", startArg, extras)
        } catch (e: Exception) {
            runCatching { clientFd.close() }
            throw e
        } finally {
            runCatching { serverFd.close() }
        }
        if (!resp.optBoolean("ok", false)) {
            runCatching { clientFd.close() }
            val code = resp.optString("error", "START_FAILED")
            val msg = resp.optString("message", "")
            throw SkydiveRejected("LiveFloat 启动失败: $code${if (msg.isNotBlank()) " ($msg)" else ""}")
        }
        val lane = LocalFastLaneClient(
            peerFd = clientFd,
            onEvent = { event -> handleFloatEvent(session, event) },
            onClosed = { reason ->
                Log.i(TAG, "[${session.id}] FastLane closed: $reason")
                session.shutdown(reason)
                if (active === session) active = null
            },
        )
        lane.start()
        val ready = withTimeoutOrNull(5_000L) { lane.ready.await() } ?: false
        if (!ready) {
            lane.close()
            throw SkydiveRejected("LiveFloat FastLane 握手超时")
        }
        return lane
    }

    private fun handleFloatEvent(session: ActiveSession, event: JSONObject) {
        val type = event.optString("type")
        when (type) {
            "selection" -> {
                if (event.optInt("index", -1) == 0 && session.state == "pill_ready") {
                    session.state = "opening"
                }
            }
            "html_ready" -> {
                val key = session.htmlReadyKey(
                    event.optInt("slot", -1),
                    event.optInt("turn", 0),
                    event.optString("sha256", ""),
                )
                session.htmlReadyWaiters.remove(key)?.complete(event)
            }
            "slot_images", "slot_images_rejected" -> {
                val turn = event.optInt("turn", 0)
                session.slotImagesWaiters.remove(turn)?.complete(event)
            }
            "pin" -> {
                val payload = event.optJSONObject("payload") ?: JSONObject()
                session.scope.launch { handlePinEvent(session, payload) }
            }
            "unpin" -> {
                val id = event.optString("id").trim()
                if (id.isNotEmpty()) {
                    session.scope.launch { handleUnpinEvent(session, id) }
                }
            }
            "html_next" -> {
                val label = event.optString("label").trim()
                val slot = event.optInt("slot", -1)
                if (slot == 0 && label.isNotEmpty()) {
                    session.scope.launch { handleNextTurn(session, label) }
                }
            }
            "error" -> {
                session.lastError = event.optString("reason", "FAST_ERROR")
                Log.w(TAG, "[${session.id}] float error: ${session.lastError}")
            }
        }
    }

    private suspend fun handlePinEvent(session: ActiveSession, payload: JSONObject) {
        val id = payload.optString("id").trim().ifEmpty { session.cardId }.take(128)
        val title = payload.optString("title").trim().ifEmpty { session.label }.take(40)
        val request = payload.optString("request").trim().ifEmpty { session.request }.take(2000)
        val icon = OnDeviceWidgetProtocol.normalizeIconMatrix(payload.optString("iconMatrix", ""))
            ?: session.iconMatrix
        val texts = payload.optJSONArray("texts")?.let { arr ->
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) add(s.take(120))
                }
            }
        }.orEmpty().ifEmpty { listOf("HTML5 互动工具") }
        val html = session.htmlSource
        session.pinnedId = id
        session.currentTexts = texts
        if (!html.isNullOrBlank()) {
            val savedAsset = PinnedWidgetAssetStore.get(session.appContext).save(
                PinnedWidgetAsset(
                    id = id,
                    title = title,
                    request = request,
                    engine = "html",
                    html = html,
                    iconMatrix = icon,
                    slotImages = session.slotImages,
                    texts = texts,
                    actionViews = session.actionViews,
                    sessionId = session.id,
                    turn = session.turn.coerceAtLeast(1),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            Log.i(
                TAG,
                "[${session.id}] pin asset saved=$savedAsset id=$id htmlBytes=${html.toByteArray(StandardCharsets.UTF_8).size} " +
                    "slotImages=${session.slotImages?.images?.size ?: 0}",
            )
        }
        val meta = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("request", request)
            .put("sessionId", session.id)
            .put("engine", "html")
            .put("actionViews", session.actionViews)
            .put("turn", session.turn.coerceAtLeast(1))
            .put("texts", JSONArray(texts))
            .put("updatedAt", System.currentTimeMillis())
        if (icon != null) meta.put("iconMatrix", icon)
        PinnedWidgetsStore.get(session.appContext).upsert(meta)
    }

    private fun handleUnpinEvent(session: ActiveSession, id: String) {
        PinnedWidgetAssetStore.get(session.appContext).delete(id)
        PinnedWidgetsStore.get(session.appContext).unpin(id)
        Log.i(TAG, "[${session.id}] unpinned id=$id")
    }

    private suspend fun handleNextTurn(session: ActiveSession, clickedLabel: String) {
        val config = session.config ?: return
        if (session.stopped || !config.enabled) return
        val mySeq = session.generationSeq.incrementAndGet()
        session.cancelInFlightCalls()
        val nextTurn = maxOf(session.turn, session.turnCounter.get()) + 1
        session.turnCounter.set(nextTurn)
        try {
            session.state = "generating"
            Log.i(TAG, "[${session.id}] html_next turn=$nextTurn label=$clickedLabel")
            val result = generateHtmlTurn(session, config, nextTurn, clickedLabel, mySeq = mySeq)
            if (session.stopped || session.generationSeq.get() != mySeq) return
            pushStage1AndDispatchStage2(session, config, result, fromPinnedCache = false, mySeq = mySeq)
        } catch (_: CancellationException) {
        } catch (e: Exception) {
            if (session.generationSeq.get() == mySeq) {
                session.lastError = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "[${session.id}] html_next failed: ${session.lastError}")
            }
        }
    }

    private data class Stage1Result(
        val turn: Int,
        val html: String,
        val iconMatrix: String?,
        val slots: List<WidgetSlot>,
        val timings: JSONObject,
    )

    private suspend fun pushStage1AndDispatchStage2(
        session: ActiveSession,
        config: DeepSeekWidgetConfig?,
        stage1: Stage1Result,
        fromPinnedCache: Boolean,
        mySeq: Int = session.generationSeq.get(),
    ) {
        if (session.stopped || session.generationSeq.get() != mySeq) return
        val lane = session.lane ?: return
        session.turn = stage1.turn
        session.htmlSource = stage1.html
        if (stage1.iconMatrix != null) {
            session.iconMatrix = stage1.iconMatrix
            OnDeviceWidgetProtocol.encodeIconFrame(0, stage1.iconMatrix)?.let { lane.sendRaw(it) }
        }
        val (shaHex, htmlFrame) = OnDeviceWidgetProtocol.encodeHtmlFrame(0, stage1.turn, stage1.html)
        val mountedDeferred = CompletableDeferred<JSONObject>()
        val waiterKey = session.htmlReadyKey(0, stage1.turn, shaHex)
        session.htmlReadyWaiters[waiterKey] = mountedDeferred

        if (!lane.sendRaw(htmlFrame)) {
            session.htmlReadyWaiters.remove(waiterKey)
            throw IOException("Failed to push -2 HTML frame")
        }
        session.lastTimings = stage1.timings
        session.state = "ready"

        Log.i(TAG, "[${session.id}] stage1 pushed turn=${stage1.turn} slots=${stage1.slots.size} timings=${stage1.timings}")

        if (stage1.slots.isEmpty()) {
            // Keep raw screenshot alive until session.shutdown() so in-place update_widget can crop new slots later.
            return
        }

        if (fromPinnedCache) {
            val cached = session.slotImages ?: return
            val allIds = stage1.slots.map { it.id }
            val missing = allIds.filter { !cached.images.containsKey(it) }
            val payload = OnDeviceWidgetProtocol.sanitizeSlotImagesPayload(
                SlotImagesPayload(cached.images, missing).toJson(),
            ) ?: return
            val mounted = withTimeoutOrNull(15_000L) { mountedDeferred.await() } ?: return
            if (session.stopped || session.turn != stage1.turn) return
            val pushStart = SystemClock.elapsedRealtime()
            val encoded = OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, stage1.turn, payload) ?: return
            val ackWaiter = CompletableDeferred<JSONObject>()
            session.slotImagesWaiters[stage1.turn] = ackWaiter
            lane.sendRaw(encoded.second)
            val ack = withTimeoutOrNull(6_000L) { ackWaiter.await() }
            session.slotImagesWaiters.remove(stage1.turn)
            val s2 = JSONObject()
                .put("turn", stage1.turn)
                .put("source", "offline-pin-cache")
                .put("foundCount", payload.images.size)
                .put("missingIds", JSONArray(payload.missing))
                .put("jsonBytes", encoded.first.toByteArray(StandardCharsets.UTF_8).size)
                .put("pushMs", SystemClock.elapsedRealtime() - pushStart)
                .put("acked", ack?.optString("type") == "slot_images")
                .put("htmlReadyY", mounted.optInt("bodyY", 0))
            session.lastStage2Timings = s2
            Log.i(TAG, "[${session.id}] stage2 offline cache restored $s2")
            return
        }

        // Live Stage 2: DeepSeek Vision bbox lookup (reusing Stage 1's prefix cache when available)
        // + Android native Bitmap cropping from the full-res screenshot.
        // Keep rawScreenRef/visionJpegRef alive until session.shutdown() so in-place updates can crop new slots.
        val rawBitmap = synchronized(session.screenLock) { session.rawScreenRef.get()?.takeIf { !it.isRecycled } }
        val cachedJpeg = session.visionJpegRef.get()
        val reusePrefix = session.stage1HasScreenshot && session.messages.isNotEmpty()
        if (config == null || rawBitmap == null || rawBitmap.isRecycled) {
            val fallbackMissing = SlotImagesPayload(emptyMap(), stage1.slots.map { it.id })
            val encoded = OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, stage1.turn, fallbackMissing) ?: return
            withTimeoutOrNull(15_000L) { mountedDeferred.await() }
            if (!session.stopped && session.generationSeq.get() == mySeq && session.turn == stage1.turn) {
                lane.sendRaw(encoded.second)
            }
            return
        }

        val t0 = SystemClock.elapsedRealtime()
        var visionPrepMs = session.visionPrepMs ?: 0L
        var visionMs = 0L
        var cropMs = 0L
        var imageSizes: Map<String, Int> = emptyMap()
        var visionModel = config.model
        var visionTokens: Int? = null
        var visionCacheHitTokens: Int? = null
        var visionCacheMissTokens: Int? = null
        var stage2Error: String? = null
        val allIds = stage1.slots.map { it.id }

        val payload: SlotImagesPayload = try {
            val vis = if (reusePrefix) {
                val snapshot = synchronized(session.messages) { ArrayList(session.messages) }
                Log.i(TAG, "[${session.id}] stage2 reusing Stage 1 session prefix (${snapshot.size} msgs, zero image re-upload)")
                callDeepSeekVisionBoxes(session, config, visionJpeg = null, slots = stage1.slots, sessionMessages = snapshot)
            } else {
                val visionJpeg = if (cachedJpeg != null) {
                    Log.i(TAG, "[${session.id}] reusing Stage 1 vision jpeg bytes=${cachedJpeg.size} prepMs=${visionPrepMs}ms")
                    cachedJpeg
                } else {
                    val prep = OnDeviceBitmapProcessor.prepareVisionJpeg(rawBitmap)
                    visionPrepMs = prep.prepMs
                    session.visionPrepMs = prep.prepMs
                    session.visionJpegBytes = prep.jpegBytes.size
                    Log.i(TAG, "[${session.id}] vision jpeg ready ${prep.width}x${prep.height} bytes=${prep.jpegBytes.size} prepMs=${prep.prepMs}ms")
                    prep.jpegBytes
                }
                callDeepSeekVisionBoxes(session, config, visionJpeg = visionJpeg, slots = stage1.slots, sessionMessages = null)
            }
            visionMs = vis.visionMs
            visionModel = vis.model
            visionTokens = vis.totalTokens
            visionCacheHitTokens = vis.cacheHitTokens
            visionCacheMissTokens = vis.cacheMissTokens
            val missingSet = LinkedHashSet<String>(vis.missing)
            var foundImages: Map<String, String> = emptyMap()
            if (vis.found.isNotEmpty()) {
                val cropped = synchronized(session.screenLock) {
                    if (!rawBitmap.isRecycled) OnDeviceBitmapProcessor.cropSlots(rawBitmap, vis.found) else null
                }
                if (cropped != null) {
                    cropMs = cropped.cropMs
                    foundImages = cropped.images
                    imageSizes = cropped.sizes
                    missingSet.addAll(cropped.missing)
                } else {
                    missingSet.addAll(vis.found.map { it.first })
                }
            }
            val missingFinal = allIds.filter { missingSet.contains(it) || !foundImages.containsKey(it) }
            SlotImagesPayload(foundImages, missingFinal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stage2Error = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "[${session.id}] stage2 warn: $stage2Error")
            SlotImagesPayload(emptyMap(), allIds)
        }

        val mounted = withTimeoutOrNull(15_000L) { mountedDeferred.await() }
        if (session.stopped || session.generationSeq.get() != mySeq || session.turn != stage1.turn) return
        val stage1MountedAt = SystemClock.elapsedRealtime()

        val sanitized = OnDeviceWidgetProtocol.sanitizeSlotImagesPayload(payload.toJson())
            ?: SlotImagesPayload(emptyMap(), allIds)
        val encoded = OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, stage1.turn, sanitized) ?: return
        val pushStart = SystemClock.elapsedRealtime()
        val ackWaiter = CompletableDeferred<JSONObject>()
        session.slotImagesWaiters[stage1.turn] = ackWaiter
        lane.sendRaw(encoded.second)
        val ack = withTimeoutOrNull(6_000L) { ackWaiter.await() }
        session.slotImagesWaiters.remove(stage1.turn)
        val pushMs = SystemClock.elapsedRealtime() - pushStart

        session.slotImages = sanitized
        session.slotImagesTurn = stage1.turn
        session.pinnedId?.let { pinnedId ->
            val currentHtml = session.htmlSource
            if (!currentHtml.isNullOrBlank()) {
                PinnedWidgetAssetStore.get(session.appContext).save(
                    PinnedWidgetAsset(
                        id = pinnedId,
                        title = session.label,
                        request = session.request,
                        engine = "html",
                        html = currentHtml,
                        iconMatrix = session.iconMatrix,
                        slotImages = sanitized,
                        texts = listOf("HTML5 互动工具"),
                        actionViews = session.actionViews,
                        sessionId = session.id,
                        turn = stage1.turn,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }

        val sizesJson = JSONObject()
        for ((k, v) in imageSizes) sizesJson.put(k, v)
        val s2 = JSONObject()
            .put("turn", stage1.turn)
            .put("slots", JSONArray(allIds))
            .put("foundCount", sanitized.images.size)
            .put("missingIds", JSONArray(sanitized.missing))
            .put("screenCaptureMs", session.screenCaptureMs ?: JSONObject.NULL)
            .put("visionPrepMs", visionPrepMs)
            .put("visionMs", visionMs)
            .put("cropMs", cropMs)
            .put("pushMs", pushMs)
            .put("totalMs", SystemClock.elapsedRealtime() - t0)
            .put("waitMountedMs", if (mounted != null) SystemClock.elapsedRealtime() - stage1MountedAt else JSONObject.NULL)
            .put("jsonBytes", encoded.first.toByteArray(StandardCharsets.UTF_8).size)
            .put("imageBytes", sizesJson)
            .put("visionModel", visionModel)
            .put("visionTokens", visionTokens ?: JSONObject.NULL)
            .put("reusedPrefix", reusePrefix)
            .put("cacheHitTokens", visionCacheHitTokens ?: JSONObject.NULL)
            .put("cacheMissTokens", visionCacheMissTokens ?: JSONObject.NULL)
            .put("acked", ack?.optString("type") == "slot_images")
        if (stage2Error != null) s2.put("error", stage2Error)
        session.lastStage2Timings = s2
        session.lastTimings?.put("stage2", s2)
        Log.i(TAG, "[${session.id}] stage2 turn=${stage1.turn} patched $s2")
    }

    private suspend fun generateHtmlTurn(
        session: ActiveSession,
        config: DeepSeekWidgetConfig,
        nextTurn: Int,
        clickedLabel: String?,
        mySeq: Int = session.generationSeq.get(),
    ): Stage1Result {
        val t0 = SystemClock.elapsedRealtime()
        val stage1Jpeg = if (nextTurn == 1) session.visionJpegRef.get() else null
        val imageBase64 = stage1Jpeg?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        val hasScreenshot = !imageBase64.isNullOrEmpty()
        if (nextTurn == 1) session.stage1HasScreenshot = hasScreenshot
        val prompt = OnDeviceWidgetProtocol.buildHtmlTurnPrompt(
            nextTurn = nextTurn,
            clickedLabel = clickedLabel,
            label = session.label,
            request = session.request,
            hasScreenshot = hasScreenshot,
        )
        val workingMessages = synchronized(session.messages) { ArrayList(session.messages) }
        workingMessages.add(OnDeviceWidgetProtocol.buildHtmlTurnUserMessage(prompt, imageBase64))
        // For turn 1, persist user message immediately so an interrupted turn still keeps the screenshot prefix if needed.
        if (nextTurn == 1) {
            synchronized(session.messages) {
                session.messages.add(workingMessages.last())
            }
        }
        var lastProgressAt = 0L
        var lastPreviewLen = 0
        val hint = session.label.take(20)
        val result = generateHtmlWithRepair(
            logId = session.id,
            config = config,
            activeCalls = session.activeCalls,
            isCancelled = { session.stopped || session.generationSeq.get() != mySeq },
            workingMessages = workingMessages,
            turn = nextTurn,
            hasScreenshotInPrefix = hasScreenshot,
            screenCaptureMs = session.screenCaptureMs,
            visionPrepMs = session.visionPrepMs,
            startedAtMs = t0,
            onStreamChunk = { accumulated ->
                val lane = session.lane
                val now = SystemClock.elapsedRealtime()
                if (lane != null && now - lastProgressAt >= 280L && !session.stopped && session.generationSeq.get() == mySeq) {
                    lastProgressAt = now
                    val preview =
                        if (accumulated.length - lastPreviewLen >= 320) {
                            OnDeviceWidgetProtocol.buildStreamingPreviewHtml(accumulated)?.also {
                                lastPreviewLen = accumulated.length
                            }
                        } else {
                            null
                        }
                    lane.sendRaw(
                        OnDeviceWidgetProtocol.encodeUpdateStatusFrame(
                            slot = 0,
                            turn = nextTurn,
                            state = "streaming",
                            message = "正在生成：$hint",
                            chars = accumulated.length,
                            previewHtml = preview,
                        ),
                    )
                }
            },
        )
        if (session.stopped || session.generationSeq.get() != mySeq) {
            throw CancellationException("Session turn superseded")
        }
        synchronized(session.messages) {
            session.messages.clear()
            session.messages.addAll(workingMessages)
        }
        return result
    }

    private fun generateHtmlWithRepair(
        logId: String,
        config: DeepSeekWidgetConfig,
        activeCalls: MutableSet<Call>,
        isCancelled: () -> Boolean,
        workingMessages: MutableList<JSONObject>,
        turn: Int,
        hasScreenshotInPrefix: Boolean,
        screenCaptureMs: Long?,
        visionPrepMs: Long?,
        startedAtMs: Long,
        onStreamChunk: ((String) -> Unit)? = null,
    ): Stage1Result {
        var lastErr: Exception? = null
        for (attempt in 0 until 3) {
            if (isCancelled()) throw CancellationException("Cancelled")
            val gen = streamDeepSeekChatCore(
                logId = logId,
                config = config,
                activeCalls = activeCalls,
                isCancelled = isCancelled,
                messages = workingMessages,
                maxTokens = OnDeviceWidgetProtocol.DEFAULT_MAX_TOKENS,
                onChunk = onStreamChunk,
            )
            if (isCancelled() || gen.cancelled) throw CancellationException("Cancelled")
            try {
                val (iconMatrix, strippedHtml) = OnDeviceWidgetProtocol.extractAndStripHtmlIcon(gen.text)
                val html = OnDeviceWidgetProtocol.extractAndValidateHtml(strippedHtml)
                val slots = OnDeviceWidgetProtocol.extractHtmlSlots(html)
                workingMessages.add(JSONObject().put("role", "assistant").put("content", html))
                val timings = JSONObject()
                    .put("turn", turn)
                    .put("engine", "html")
                    .put("hasScreenshot", hasScreenshotInPrefix)
                    .put("screenCaptureMs", screenCaptureMs ?: JSONObject.NULL)
                    .put("visionPrepMs", visionPrepMs ?: JSONObject.NULL)
                    .put("ttftMs", gen.ttftMs ?: JSONObject.NULL)
                    .put("streamMs", gen.streamMs)
                    .put("totalMs", SystemClock.elapsedRealtime() - startedAtMs)
                    .put("bytes", html.toByteArray(StandardCharsets.UTF_8).size)
                    .put("model", gen.reportedModel ?: config.model)
                    .put("attempt", attempt + 1)
                    .put("hasIcon", iconMatrix != null)
                    .put("slotCount", slots.size)
                    .put("cacheHitTokens", gen.cacheHitTokens ?: JSONObject.NULL)
                    .put("cacheMissTokens", gen.cacheMissTokens ?: JSONObject.NULL)
                    .put("completionTokens", gen.completionTokens ?: JSONObject.NULL)
                    .put("reasoningTokens", gen.reasoningTokens ?: JSONObject.NULL)
                    .put("reasoningChars", gen.reasoningChars)
                    .put("finishReason", gen.finishReason ?: JSONObject.NULL)
                    .put("totalTokens", gen.totalTokens ?: JSONObject.NULL)
                return Stage1Result(
                    turn = turn,
                    html = html,
                    iconMatrix = iconMatrix,
                    slots = slots,
                    timings = timings,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                Log.w(TAG, "[$logId] html repair attempt=${attempt + 1} err=${e.message}")
                if (attempt == 2 || isCancelled()) break
                workingMessages.add(
                    JSONObject().put("role", "assistant").put("content", OnDeviceWidgetProtocol.stripFences(gen.text).take(12_000)),
                )
                workingMessages.add(
                    JSONObject().put("role", "user").put(
                        "content",
                        "HTML 预检未通过：${e.message}。请重新输出完整单文件 HTML5（无外部 CDN、无 markdown 代码块）。",
                    ),
                )
            }
        }
        throw lastErr ?: IOException("HTML generation failed")
    }

    private data class StreamGenResult(
        val text: String,
        val ttftMs: Long?,
        val streamMs: Long,
        val reportedModel: String?,
        val cacheHitTokens: Int? = null,
        val cacheMissTokens: Int? = null,
        val completionTokens: Int? = null,
        val reasoningTokens: Int? = null,
        val reasoningChars: Int = 0,
        val finishReason: String? = null,
        val totalTokens: Int? = null,
        val cancelled: Boolean = false,
    )

    private fun streamDeepSeekChatCore(
        logId: String,
        config: DeepSeekWidgetConfig,
        activeCalls: MutableSet<Call>,
        isCancelled: () -> Boolean,
        messages: List<JSONObject>,
        maxTokens: Int,
        onChunk: ((String) -> Unit)? = null,
    ): StreamGenResult {
        if (isCancelled()) throw CancellationException("Cancelled before stream start")
        val t0 = SystemClock.elapsedRealtime()
        var ttftMs: Long? = null
        var reportedModel: String? = null
        var cacheHitTokens: Int? = null
        var cacheMissTokens: Int? = null
        var completionTokens: Int? = null
        var reasoningTokens: Int? = null
        var reasoningChars = 0
        var finishReason: String? = null
        var totalTokens: Int? = null
        var cancelled = false
        val msgArray = JSONArray()
        synchronized(messages) {
            for (m in messages) msgArray.put(m)
        }
        val bodyJson = JSONObject()
            .put("model", config.model)
            .put("stream", true)
            .put("stream_options", JSONObject().put("include_usage", true))
            .put("thinking", JSONObject().put("type", "disabled"))
            .put("temperature", 0.12)
            .put("max_tokens", maxTokens)
            .put("messages", msgArray)
            .toString()

        val req = Request.Builder()
            .url("${config.baseUrl}/chat/completions")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(bodyJson.toRequestBody(JSON_MEDIA.toMediaType()))
            .build()

        val full = StringBuilder(4096)
        val call = streamHttp.newCall(req)
        activeCalls.add(call)
        try {
            if (isCancelled()) {
                call.cancel()
                throw CancellationException("Cancelled")
            }
            call.execute().use { res ->
                if (!res.isSuccessful) {
                    val errBody = res.body?.string().orEmpty().take(240)
                    throw IOException("DeepSeek API HTTP ${res.code}: $errBody")
                }
                val body = res.body ?: throw IOException("Empty DeepSeek response body")
                BufferedReader(InputStreamReader(body.byteStream(), StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        if (isCancelled() || call.isCanceled()) {
                            cancelled = true
                            break
                        }
                        val rawLine = br.readLine() ?: break
                        val line = rawLine.trim()
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue
                        val payload = runCatching { JSONObject(data) }.getOrNull() ?: continue
                        val model = payload.optString("model", "").trim()
                        if (model.isNotEmpty()) reportedModel = model
                        payload.optJSONObject("usage")?.let { usage ->
                            if (usage.has("prompt_cache_hit_tokens")) cacheHitTokens = usage.optInt("prompt_cache_hit_tokens")
                            if (usage.has("prompt_cache_miss_tokens")) cacheMissTokens = usage.optInt("prompt_cache_miss_tokens")
                            if (usage.has("completion_tokens")) completionTokens = usage.optInt("completion_tokens")
                            usage.optJSONObject("completion_tokens_details")?.let { details ->
                                if (details.has("reasoning_tokens")) reasoningTokens = details.optInt("reasoning_tokens")
                            }
                            if (usage.has("total_tokens")) totalTokens = usage.optInt("total_tokens")
                        }
                        val choices = payload.optJSONArray("choices") ?: continue
                        if (choices.length() == 0) continue
                        val choice0 = choices.optJSONObject(0) ?: continue
                        val fr = choice0.optString("finish_reason", "").trim()
                        if (fr.isNotEmpty() && fr != "null") finishReason = fr
                        val deltaObj = choice0.optJSONObject("delta") ?: continue
                        val reasoningDelta = deltaObj.optString("reasoning_content", "")
                        if (reasoningDelta.isNotEmpty()) reasoningChars += reasoningDelta.length
                        val delta = deltaObj.optString("content", "")
                        if (delta.isEmpty()) continue
                        if (ttftMs == null) ttftMs = SystemClock.elapsedRealtime() - t0
                        full.append(delta)
                        onChunk?.invoke(full.toString())
                    }
                }
            }
        } catch (e: IOException) {
            if (isCancelled() || call.isCanceled()) {
                cancelled = true
                Log.i(TAG, "[$logId] stream cancelled cleanly after ${SystemClock.elapsedRealtime() - t0}ms")
                throw CancellationException("DeepSeek stream cancelled")
            }
            throw e
        } finally {
            activeCalls.remove(call)
        }
        Log.i(
            TAG,
            "[$logId] stream usage hit=${cacheHitTokens ?: "?"} miss=${cacheMissTokens ?: "?"} " +
                "completion=${completionTokens ?: "?"} reasoning=${reasoningTokens ?: "?"} reasoningChars=$reasoningChars " +
                "total=${totalTokens ?: "?"} finish=${finishReason ?: "?"} cancelled=$cancelled ms=${SystemClock.elapsedRealtime() - t0}",
        )
        return StreamGenResult(
            text = full.toString(),
            ttftMs = ttftMs,
            streamMs = SystemClock.elapsedRealtime() - t0,
            reportedModel = reportedModel,
            cacheHitTokens = cacheHitTokens,
            cacheMissTokens = cacheMissTokens,
            completionTokens = completionTokens,
            reasoningTokens = reasoningTokens,
            reasoningChars = reasoningChars,
            finishReason = finishReason,
            totalTokens = totalTokens,
            cancelled = cancelled,
        )
    }

    private data class VisionBoxResult(
        val found: List<Pair<String, IntArray>>,
        val missing: List<String>,
        val model: String,
        val totalTokens: Int?,
        val cacheHitTokens: Int?,
        val cacheMissTokens: Int?,
        val visionMs: Long,
    )

    private fun callDeepSeekVisionBoxes(
        session: ActiveSession,
        config: DeepSeekWidgetConfig,
        visionJpeg: ByteArray?,
        slots: List<WidgetSlot>,
        sessionMessages: List<JSONObject>?,
    ): VisionBoxResult {
        if (session.stopped) throw CancellationException("Session stopped before vision call")
        val t0 = SystemClock.elapsedRealtime()
        val reusePrefix = !sessionMessages.isNullOrEmpty()
        val promptText = OnDeviceWidgetProtocol.buildVisionBoxesUserPrompt(slots, reuseSessionScreenshot = reusePrefix)
        val messages = JSONArray()
        if (reusePrefix) {
            for (m in sessionMessages!!) messages.put(m)
            messages.put(JSONObject().put("role", "user").put("content", promptText))
        } else {
            val jpeg = requireNotNull(visionJpeg) { "Missing vision JPEG for standalone Stage 2 call" }
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            messages.put(OnDeviceWidgetProtocol.buildHtmlTurnUserMessage(promptText, b64))
        }
        val bodyJson = JSONObject()
            .put("model", config.model)
            .put("thinking", JSONObject().put("type", "disabled"))
            .put("temperature", 0)
            .put("max_tokens", 400)
            .put("response_format", JSONObject().put("type", "json_object"))
            .put("messages", messages)
            .toString()

        val req = Request.Builder()
            .url("${config.baseUrl}/chat/completions")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(bodyJson.toRequestBody(JSON_MEDIA.toMediaType()))
            .build()

        var lastErr: Exception? = null
        for (attempt in 0 until 2) {
            if (session.stopped) throw CancellationException("Session stopped")
            val call = visionHttp.newCall(req)
            session.activeCalls.add(call)
            try {
                if (session.stopped) {
                    call.cancel()
                    throw CancellationException("Session stopped")
                }
                call.execute().use { res ->
                    if (!res.isSuccessful) {
                        val errBody = res.body?.string().orEmpty().take(240)
                        throw IOException("DeepSeek Vision HTTP ${res.code}: $errBody")
                    }
                    val json = JSONObject(res.body?.string().orEmpty())
                    val rawContent = json.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content", "")
                        .orEmpty()
                        .trim()
                    val (found, missing) = OnDeviceWidgetProtocol.parseVisionBoxesResponse(rawContent, slots)
                    val usage = json.optJSONObject("usage")
                    val totalTokens = if (usage != null && usage.has("total_tokens")) usage.optInt("total_tokens") else null
                    val cacheHitTokens = if (usage != null && usage.has("prompt_cache_hit_tokens")) usage.optInt("prompt_cache_hit_tokens") else null
                    val cacheMissTokens = if (usage != null && usage.has("prompt_cache_miss_tokens")) usage.optInt("prompt_cache_miss_tokens") else null
                    val completionTokens = if (usage != null && usage.has("completion_tokens")) usage.optInt("completion_tokens") else null
                    val model = json.optString("model", config.model).ifBlank { config.model }
                    Log.i(
                        TAG,
                        "[${session.id}] vision usage reusePrefix=$reusePrefix hit=${cacheHitTokens ?: "?"} miss=${cacheMissTokens ?: "?"} " +
                            "completion=${completionTokens ?: "?"} total=${totalTokens ?: "?"} ms=${SystemClock.elapsedRealtime() - t0}",
                    )
                    return VisionBoxResult(
                        found = found,
                        missing = missing,
                        model = model,
                        totalTokens = totalTokens,
                        cacheHitTokens = cacheHitTokens,
                        cacheMissTokens = cacheMissTokens,
                        visionMs = SystemClock.elapsedRealtime() - t0,
                    )
                }
            } catch (e: IOException) {
                if (session.stopped || call.isCanceled()) {
                    Log.i(TAG, "[${session.id}] vision request cancelled cleanly")
                    throw CancellationException("DeepSeek vision cancelled")
                }
                lastErr = e
                if (attempt == 0 && !session.stopped) {
                    Log.w(TAG, "[${session.id}] vision request retry after IOException: ${e.message}")
                    continue
                }
                throw e
            } finally {
                session.activeCalls.remove(call)
            }
        }
        throw lastErr ?: IOException("DeepSeek Vision failed")
    }

    private fun loadHtmlGuide(context: Context): String {
        cachedGuide?.let { return it }
        val loaded = runCatching {
            context.assets.open(HTML_GUIDE_ASSET).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return (loaded ?: OnDeviceWidgetProtocol.EMBEDDED_HTML_WIDGET_GUIDE).also { cachedGuide = it }
    }
}
