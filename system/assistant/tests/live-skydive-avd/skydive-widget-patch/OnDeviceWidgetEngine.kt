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
        @Volatile var lastTimings: JSONObject? = null
        @Volatile var lastStage2Timings: JSONObject? = null
        @Volatile var lastError: String? = null
        @Volatile var stopped: Boolean = false
        val startedAtMs: Long = System.currentTimeMillis()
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

        fun recycleScreen() {
            visionJpegRef.set(null)
            val bmp = rawScreenRef.getAndSet(null) ?: return
            if (!bmp.isRecycled) {
                runCatching { bmp.recycle() }
            }
        }

        fun shutdown(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            stopped = true
            state = "closed"
            if (lastError == null && reason != "EOF" && reason != "STOP" && reason != "REPLACED") {
                lastError = reason
            }
            recycleScreen()
            val pendingCalls = ArrayList(activeCalls)
            activeCalls.clear()
            pendingCalls.forEach { call -> runCatching { call.cancel() } }
            htmlReadyWaiters.values.forEach { it.cancel() }
            htmlReadyWaiters.clear()
            slotImagesWaiters.values.forEach { it.cancel() }
            slotImagesWaiters.clear()
            runCatching { lane?.close() }
            lane = null
            job?.cancel()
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

    fun statusJson(): JSONObject {
        val cur = active
        return JSONObject()
            .put("activeSession", cur?.statusObject() ?: JSONObject.NULL)
            .put("lastSummary", lastSummary ?: JSONObject.NULL)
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
            val stage1Deferred = session.scope.async {
                generateHtmlTurn(session, config, nextTurn = 1, clickedLabel = null)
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
                    if (session.stopped) return@launch
                    pushStage1AndDispatchStage2(session, config, stage1, fromPinnedCache = false)
                } catch (_: CancellationException) {
                    session.recycleScreen()
                } catch (e: Exception) {
                    session.lastError = e.message ?: e.javaClass.simpleName
                    session.recycleScreen()
                    Log.w(TAG, "[$sessionId] stage1 failed: ${session.lastError}")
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
            session.job = session.scope.launch {
                try {
                    pushStage1AndDispatchStage2(session, config, stage1, fromPinnedCache = true)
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

    suspend fun clear(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        mutex.withLock {
            stopActiveLocked(app, "STOP")
        }
        "Floating widget card and pill cleared completely."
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
        val nextTurn = session.turn + 1
        try {
            session.state = "generating"
            Log.i(TAG, "[${session.id}] html_next turn=$nextTurn label=$clickedLabel")
            val result = generateHtmlTurn(session, config, nextTurn, clickedLabel)
            if (session.stopped) return
            pushStage1AndDispatchStage2(session, config, result, fromPinnedCache = false)
        } catch (_: CancellationException) {
        } catch (e: Exception) {
            session.lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "[${session.id}] html_next failed: ${session.lastError}")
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
    ) {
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
            // Free the raw screenshot promptly if this widget doesn't need cutout images.
            session.recycleScreen()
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
        val rawBitmap = session.rawScreenRef.getAndSet(null)
        val cachedJpeg = session.visionJpegRef.getAndSet(null)
        val reusePrefix = session.stage1HasScreenshot && session.messages.isNotEmpty()
        if (config == null || rawBitmap == null || rawBitmap.isRecycled) {
            session.recycleScreen()
            val fallbackMissing = SlotImagesPayload(emptyMap(), stage1.slots.map { it.id })
            val encoded = OnDeviceWidgetProtocol.encodeSlotImagesFrame(0, stage1.turn, fallbackMissing) ?: return
            withTimeoutOrNull(15_000L) { mountedDeferred.await() }
            if (!session.stopped && session.turn == stage1.turn) {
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
                val cropped = OnDeviceBitmapProcessor.cropSlots(rawBitmap, vis.found)
                cropMs = cropped.cropMs
                foundImages = cropped.images
                imageSizes = cropped.sizes
                missingSet.addAll(cropped.missing)
            }
            val missingFinal = allIds.filter { missingSet.contains(it) || !foundImages.containsKey(it) }
            SlotImagesPayload(foundImages, missingFinal)
        } catch (e: Exception) {
            stage2Error = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "[${session.id}] stage2 warn: $stage2Error")
            SlotImagesPayload(emptyMap(), allIds)
        } finally {
            // Release full-res screenshot memory immediately once vision + cropping finish!
            if (!rawBitmap.isRecycled) runCatching { rawBitmap.recycle() }
        }

        val mounted = withTimeoutOrNull(15_000L) { mountedDeferred.await() }
        if (session.stopped || session.turn != stage1.turn) return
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
        session.messages.add(OnDeviceWidgetProtocol.buildHtmlTurnUserMessage(prompt, imageBase64))

        var lastErr: Exception? = null
        for (attempt in 0 until 3) {
            if (session.stopped) throw CancellationException("Session stopped")
            val gen = streamDeepSeekChat(session, config, session.messages, maxTokens = OnDeviceWidgetProtocol.DEFAULT_MAX_TOKENS)
            if (session.stopped || gen.cancelled) throw CancellationException("Session stopped")
            try {
                val (iconMatrix, strippedHtml) = OnDeviceWidgetProtocol.extractAndStripHtmlIcon(gen.text)
                val html = OnDeviceWidgetProtocol.extractAndValidateHtml(strippedHtml)
                val slots = OnDeviceWidgetProtocol.extractHtmlSlots(html)
                session.messages.add(JSONObject().put("role", "assistant").put("content", html))
                val timings = JSONObject()
                    .put("turn", nextTurn)
                    .put("engine", "html")
                    .put("hasScreenshot", hasScreenshot)
                    .put("screenCaptureMs", session.screenCaptureMs ?: JSONObject.NULL)
                    .put("visionPrepMs", session.visionPrepMs ?: JSONObject.NULL)
                    .put("ttftMs", gen.ttftMs ?: JSONObject.NULL)
                    .put("streamMs", gen.streamMs)
                    .put("totalMs", SystemClock.elapsedRealtime() - t0)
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
                    turn = nextTurn,
                    html = html,
                    iconMatrix = iconMatrix,
                    slots = slots,
                    timings = timings,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                Log.w(TAG, "[${session.id}] html repair attempt=${attempt + 1} err=${e.message}")
                if (attempt == 2 || session.stopped) break
                session.messages.add(
                    JSONObject().put("role", "assistant").put("content", OnDeviceWidgetProtocol.stripFences(gen.text).take(12_000)),
                )
                session.messages.add(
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

    private fun streamDeepSeekChat(
        session: ActiveSession,
        config: DeepSeekWidgetConfig,
        messages: List<JSONObject>,
        maxTokens: Int,
    ): StreamGenResult {
        if (session.stopped) throw CancellationException("Session stopped before stream start")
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
        session.activeCalls.add(call)
        try {
            if (session.stopped) {
                call.cancel()
                throw CancellationException("Session stopped")
            }
            call.execute().use { res ->
                if (!res.isSuccessful) {
                    val errBody = res.body?.string().orEmpty().take(240)
                    throw IOException("DeepSeek API HTTP ${res.code}: $errBody")
                }
                val body = res.body ?: throw IOException("Empty DeepSeek response body")
                BufferedReader(InputStreamReader(body.byteStream(), StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        if (session.stopped || call.isCanceled()) {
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
                    }
                }
            }
        } catch (e: IOException) {
            if (session.stopped || call.isCanceled()) {
                cancelled = true
                Log.i(TAG, "[${session.id}] stream cancelled cleanly after ${SystemClock.elapsedRealtime() - t0}ms")
                throw CancellationException("DeepSeek stream cancelled")
            }
            throw e
        } finally {
            session.activeCalls.remove(call)
        }
        Log.i(
            TAG,
            "[${session.id}] stream usage hit=${cacheHitTokens ?: "?"} miss=${cacheMissTokens ?: "?"} " +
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
