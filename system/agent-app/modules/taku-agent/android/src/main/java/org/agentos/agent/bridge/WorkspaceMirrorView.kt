package org.agentos.agent.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.ImageView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure fitCenter coordinate mapping and tap/swipe classification for [WorkspaceMirrorView],
 * matching `MirrorActivity`'s gesture math so in-app takeover touches land on the exact pixels.
 */
internal object WorkspaceMirrorGeometry {
  const val TAP_MAX_DISTANCE_PX = 18f
  const val TAP_MAX_DURATION_MS = 500L
  const val SWIPE_MIN_DURATION_MS = 150L
  const val SWIPE_MAX_DURATION_MS = 1200L

  data class FramePoint(val x: Float, val y: Float)

  fun mapToFrame(
    viewWidth: Int,
    viewHeight: Int,
    frameWidth: Int,
    frameHeight: Int,
    touchX: Float,
    touchY: Float,
  ): FramePoint? {
    if (viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return null
    val scale = minOf(viewWidth.toFloat() / frameWidth.toFloat(), viewHeight.toFloat() / frameHeight.toFloat())
    if (scale <= 0f) return null
    val left = (viewWidth - frameWidth * scale) / 2f
    val top = (viewHeight - frameHeight * scale) / 2f
    val x = (touchX - left) / scale
    val y = (touchY - top) / scale
    if (x < 0f || y < 0f || x >= frameWidth || y >= frameHeight) return null
    return FramePoint(x, y)
  }

  fun classifyGesture(down: FramePoint, up: FramePoint, durationMs: Long): Map<String, Any> {
    val clampedDuration = durationMs.coerceAtLeast(0L)
    val distance = hypot((up.x - down.x).toDouble(), (up.y - down.y).toDouble()).toFloat()
    return if (distance < TAP_MAX_DISTANCE_PX && clampedDuration < TAP_MAX_DURATION_MS) {
      mapOf(
        "type" to "tap",
        "x" to up.x.roundToInt(),
        "y" to up.y.roundToInt(),
      )
    } else {
      mapOf(
        "type" to "swipe",
        "fromX" to down.x.roundToInt(),
        "fromY" to down.y.roundToInt(),
        "toX" to up.x.roundToInt(),
        "toY" to up.y.roundToInt(),
        "durationMs" to clampedDuration.coerceIn(SWIPE_MIN_DURATION_MS, SWIPE_MAX_DURATION_MS).toInt(),
      )
    }
  }
}

/**
 * In-app live mirror for a phone background workspace screen.
 *
 * Reads JPEG frames serially on a single background thread from
 * `content://org.agentos.assistant.agent-gateway/preview/{threadId}/{screenKey}/{generation}`
 * at ~220 ms intervals, recycles superseded bitmaps on swap/detach to avoid OOM, renders with
 * `FIT_CENTER`, and maps touch gestures to real background-screen pixel coordinates when
 * [interactive] is true.
 */
class WorkspaceMirrorView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  companion object {
    private const val AUTHORITY = "org.agentos.assistant.agent-gateway"
    private const val FRAME_INTERVAL_MS = 220L
    private const val ERROR_BACKOFF_MS = 600L
    private const val CATALOG_REFRESH_MS = 2500L
    private const val MAX_FRAME_BYTES = 4_000_000
    private const val INTERRUPTED_THRESHOLD = 3
  }

  override val shouldUseAndroidLayout = true

  var threadId: String = ""
  var screenKey: String = ""
  var generation: String = ""
  var interactive: Boolean = false
  var active: Boolean = false

  private val onMirrorInput by EventDispatcher()
  private val onFrameState by EventDispatcher()

  private val mainHandler = Handler(Looper.getMainLooper())
  private val tokenCounter = AtomicInteger(0)
  private var executor: ScheduledExecutorService? = null
  private var scheduled: ScheduledFuture<*>? = null

  private var attached = false
  private var currentLeaseKey = ""
  private var currentBitmap: Bitmap? = null
  private var frameWidth = 0
  private var frameHeight = 0
  private var lastState = ""

  // Accessed only on the single-threaded frame worker.
  private var lastCatalogRefreshMs = 0L
  private var lastCatalogThreadId = ""
  private var consecutiveFailures = 0

  // Touch tracking (main thread only).
  private var tracking = false
  private var downPoint: WorkspaceMirrorGeometry.FramePoint? = null
  private var downAt = 0L

  private val image = ImageView(context).apply {
    scaleType = ImageView.ScaleType.FIT_CENTER
    setOnTouchListener { _, event -> handleTouch(event) }
  }

  init {
    addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
  }

  fun syncState() {
    if (!interactive) cancelGesture()
    val leaseKey = if (hasValidLease()) "$threadId/$screenKey/$generation" else ""
    val leaseChanged = leaseKey != currentLeaseKey
    if (leaseChanged) {
      currentLeaseKey = leaseKey
      clearFrame()
      emitFrameState("connecting")
    }
    if (attached && active && leaseKey.isNotEmpty()) {
      if (leaseChanged || scheduled == null) startPolling()
    } else {
      stopPolling()
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    attached = true
    syncState()
  }

  override fun onDetachedFromWindow() {
    attached = false
    cancelGesture()
    stopPolling()
    shutdownExecutor()
    clearFrame()
    super.onDetachedFromWindow()
  }

  private fun hasValidLease(): Boolean =
    threadId.isNotBlank() && screenKey.isNotBlank() && generation.isNotBlank()

  private fun ensureExecutor(): ScheduledExecutorService {
    val existing = executor
    if (existing != null && !existing.isShutdown) return existing
    return Executors.newSingleThreadScheduledExecutor { runnable ->
      Thread(runnable, "taku-workspace-mirror").apply { isDaemon = true }
    }.also { executor = it }
  }

  private fun shutdownExecutor() {
    scheduled?.cancel(false)
    scheduled = null
    executor?.shutdownNow()
    executor = null
  }

  private fun startPolling() {
    stopPolling()
    val token = tokenCounter.incrementAndGet()
    val tid = threadId
    val key = screenKey
    val gen = generation
    val pool = ensureExecutor()
    scheduled = pool.schedule({
      consecutiveFailures = 0
      lastCatalogRefreshMs = 0L
      pullFrameLoop(token, tid, key, gen)
    }, 0L, TimeUnit.MILLISECONDS)
  }

  private fun stopPolling() {
    tokenCounter.incrementAndGet()
    scheduled?.cancel(false)
    scheduled = null
  }

  private fun pullFrameLoop(token: Int, tid: String, key: String, gen: String) {
    if (token != tokenCounter.get()) return
    var nextDelay = FRAME_INTERVAL_MS
    try {
      ensureCatalogFresh(tid)
      val uri = Uri.Builder()
        .scheme("content")
        .authority(AUTHORITY)
        .appendPath("preview")
        .appendPath(tid)
        .appendPath(key)
        .appendPath(gen)
        .build()
      val bytes = readPreviewBytes(uri)
      val bitmap = if (bytes.isNotEmpty()) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
      if (bitmap != null) {
        consecutiveFailures = 0
        mainHandler.post {
          if (attached && active && token == tokenCounter.get()) {
            applyBitmap(bitmap)
          } else {
            bitmap.recycle()
          }
        }
      } else {
        throw IOException("EMPTY_FRAME")
      }
    } catch (_: Exception) {
      lastCatalogRefreshMs = 0L
      consecutiveFailures += 1
      if (consecutiveFailures >= INTERRUPTED_THRESHOLD) {
        nextDelay = ERROR_BACKOFF_MS
        mainHandler.post {
          if (attached && active && token == tokenCounter.get()) {
            emitFrameState("interrupted")
          }
        }
      }
    }
    if (token != tokenCounter.get()) return
    val pool = executor ?: return
    if (pool.isShutdown) return
    try {
      scheduled = pool.schedule({ pullFrameLoop(token, tid, key, gen) }, nextDelay, TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
      // Executor was shut down while scheduling.
    }
  }

  /**
   * `AgentGatewayProvider`'s `/preview/...` reads from a verified catalog with a 5 s TTL
   * (`ChatWorkspacePreviewProtocol.CATALOG_MAX_AGE_MS`). Refreshing `getWorkspaces` periodically
   * keeps the preview stream alive even when opened from `/workspaces` rather than chat.
   */
  private fun ensureCatalogFresh(tid: String) {
    val now = SystemClock.elapsedRealtime()
    if (lastCatalogThreadId == tid && now - lastCatalogRefreshMs < CATALOG_REFRESH_MS) return
    val response = GatewayTransport.call(context.contentResolver,
      Uri.parse("content://$AUTHORITY"),
      "getWorkspaces",
      JSONObject().put("threadId", tid).toString(),
      null,
    )
    if (response != null) {
      lastCatalogThreadId = tid
      lastCatalogRefreshMs = now
    }
  }

  private fun readPreviewBytes(uri: Uri): ByteArray {
    val stream = GatewayTransport.open(context.contentResolver, uri) ?: throw IOException("FRAME_UNAVAILABLE")
    return stream.use { input ->
      val out = ByteArrayOutputStream()
      val buffer = ByteArray(16 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (out.size() + count > MAX_FRAME_BYTES) throw IOException("FRAME_TOO_LARGE")
        out.write(buffer, 0, count)
      }
      out.toByteArray()
    }
  }

  private fun applyBitmap(bitmap: Bitmap) {
    val previous = currentBitmap
    currentBitmap = bitmap
    val dimsChanged = frameWidth != bitmap.width || frameHeight != bitmap.height
    frameWidth = bitmap.width
    frameHeight = bitmap.height
    image.setImageBitmap(bitmap)
    if (previous != null && previous !== bitmap && !previous.isRecycled) {
      previous.recycle()
    }
    if (lastState != "connected" || dimsChanged) {
      emitFrameState("connected", bitmap.width, bitmap.height)
    }
  }

  private fun clearFrame() {
    val previous = currentBitmap
    currentBitmap = null
    frameWidth = 0
    frameHeight = 0
    image.setImageDrawable(null)
    if (previous != null && !previous.isRecycled) {
      previous.recycle()
    }
  }

  private fun emitFrameState(state: String, width: Int = frameWidth, height: Int = frameHeight) {
    lastState = state
    onFrameState(
      mapOf(
        "state" to state,
        "width" to width,
        "height" to height,
      ),
    )
  }

  private fun handleTouch(event: MotionEvent): Boolean {
    if (!interactive || !active || frameWidth <= 0 || frameHeight <= 0) {
      cancelGesture()
      return false
    }
    val mapped = WorkspaceMirrorGeometry.mapToFrame(
      image.width,
      image.height,
      frameWidth,
      frameHeight,
      event.x,
      event.y,
    )
    if (event.actionMasked == MotionEvent.ACTION_CANCEL || mapped == null) {
      cancelGesture()
      return true
    }
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      image.parent?.requestDisallowInterceptTouchEvent(true)
      tracking = true
      downPoint = mapped
      downAt = event.eventTime
      return true
    }
    if (event.actionMasked == MotionEvent.ACTION_UP && tracking) {
      val start = downPoint
      cancelGesture()
      if (start != null) {
        onMirrorInput(WorkspaceMirrorGeometry.classifyGesture(start, mapped, event.eventTime - downAt))
        image.performClick()
      }
      return true
    }
    return true
  }

  private fun cancelGesture() {
    tracking = false
    downPoint = null
    image.parent?.requestDisallowInterceptTouchEvent(false)
  }
}
