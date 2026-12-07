package org.agentos.agent.home.vision

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock

/**
 * "Look at my screen" for Live Talk. MediaProjection needs the user's consent token and, from
 * Android 14, a running `mediaProjection` foreground service before the token is redeemed, so the
 * projection lives here rather than in the chat module. The ongoing notification doubles as the
 * system-visible "Taku is looking at your screen" indicator, with a Stop action.
 *
 * Frames: a VirtualDisplay at most [VisionFrames.SCREEN_WIDTH] wide into an RGBA ImageReader,
 * sampled at most once per [VisionFrames.SEND_INTERVAL_MS], JPEG ≤ [VisionFrames.MAX_FRAME_BYTES].
 */
class ScreenVisionService : Service() {
  private var projection: MediaProjection? = null
  private var display: VirtualDisplay? = null
  private var reader: ImageReader? = null
  private var thread: HandlerThread? = null
  private val throttle = FrameThrottle(VisionFrames.SEND_INTERVAL_MS)
  private var generation = 0

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) { LiveVision.screenEnded(null, null); stopSelf(); return START_NOT_STICKY }
    val resultCode = intent?.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
    @Suppress("DEPRECATION") val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
    if (projection == null) generation = intent?.getIntExtra(EXTRA_GENERATION, 0) ?: 0
    try {
      startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    } catch (_: Exception) {
      LiveVision.screenEnded(generation, "SCREEN_UNAVAILABLE"); stopSelf(); return START_NOT_STICKY
    }
    if (projection != null) return START_NOT_STICKY
    if (resultCode != Activity.RESULT_OK || data == null) { LiveVision.screenEnded(generation, "SCREEN_DENIED"); stopSelf(); return START_NOT_STICKY }
    val granted = try {
      getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
    } catch (_: Exception) { null }
    if (granted == null) { LiveVision.screenEnded(generation, "SCREEN_UNAVAILABLE"); stopSelf(); return START_NOT_STICKY }
    projection = granted
    begin(granted)
    return START_NOT_STICKY
  }

  private fun begin(granted: MediaProjection) {
    val worker = HandlerThread("live-vision-screen").apply { start() }
    thread = worker
    val handler = Handler(worker.looper)
    // Android 14 requires the callback before createVirtualDisplay; it also fires when the user
    // stops sharing from the system UI.
    granted.registerCallback(object : MediaProjection.Callback() {
      override fun onStop() { LiveVision.screenEnded(generation, null); stopSelf() }
    }, handler)
    val metrics = resources.displayMetrics
    val (width, height) = VisionFrames.scaled(metrics.widthPixels, metrics.heightPixels, VisionFrames.SCREEN_WIDTH)
    val density = (metrics.densityDpi * width / metrics.widthPixels.coerceAtLeast(1)).coerceAtLeast(120)
    val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    reader = imageReader
    imageReader.setOnImageAvailableListener({ r ->
      val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
      try {
        if (!throttle.allow(SystemClock.elapsedRealtime())) return@setOnImageAvailableListener
        val plane = image.planes[0]
        val rowPixels = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        val frame = if (rowPixels == image.width) padded else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        VisionJpeg.encode(frame, VisionFrames.SCREEN_QUALITY)?.let { LiveVision.screenFrame(generation, it) }
      } catch (_: Exception) {
        // Skip a frame that could not be read; the next one is a second away.
      } finally {
        image.close()
      }
    }, handler)
    display = try {
      granted.createVirtualDisplay("taku-live-vision", width, height, density,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader.surface, null, handler)
    } catch (_: Exception) {
      LiveVision.screenEnded(generation, "SCREEN_UNAVAILABLE"); stopSelf(); null
    }
  }

  private fun notification(): Notification {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Live Talk screen sharing", NotificationManager.IMPORTANCE_LOW))
    val stop = android.app.PendingIntent.getService(this, 0, Intent(this, ScreenVisionService::class.java).setAction(ACTION_STOP),
      android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
    val zh = resources.configuration.locales[0]?.language == "zh"
    return Notification.Builder(this, CHANNEL)
      .setSmallIcon(applicationInfo.icon)
      .setContentTitle(if (zh) "Taku 正在看屏幕" else "Taku is looking at your screen")
      .setContentText(if (zh) "实时语音通话中，每秒最多一帧" else "Live Talk, at most one frame per second")
      .setOngoing(true)
      .addAction(Notification.Action.Builder(null, if (zh) "停止" else "Stop", stop).build())
      .build()
  }

  override fun onDestroy() {
    runCatching { display?.release() }
    runCatching { reader?.close() }
    runCatching { projection?.stop() }
    thread?.quitSafely()
    display = null; reader = null; projection = null; thread = null
    super.onDestroy()
  }

  companion object {
    private const val CHANNEL = "taku_live_vision"
    private const val NOTIFICATION_ID = 0x7a1e
    private const val EXTRA_RESULT = "resultCode"
    private const val EXTRA_DATA = "data"
    private const val EXTRA_GENERATION = "generation"
    private const val ACTION_STOP = "org.agentos.agent.home.vision.STOP_SCREEN"

    fun start(context: Context, resultCode: Int, data: Intent, generation: Int) {
      context.startForegroundService(Intent(context, ScreenVisionService::class.java)
        .putExtra(EXTRA_RESULT, resultCode).putExtra(EXTRA_DATA, data).putExtra(EXTRA_GENERATION, generation))
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, ScreenVisionService::class.java))
    }

    fun consentIntent(context: Context): Intent =
      context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()
  }
}
