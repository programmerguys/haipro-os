package org.agentos.agent.home.vision

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.Executor

/**
 * Camera2 for Live Talk, with the owner's view and the model's view decoupled:
 *
 * - **Preview** (what the owner sees): the camera's hardware stream straight into the call sheet's TextureView
 *   ([setPreview]), at [VisionFrames.PREVIEW_FPS] when the lens offers it — no CPU copy, no bitmap, no JS.
 * - **Analysis** (what the model sees): a small YUV [ImageReader] on the same session; only a frame due under
 *   [VisionFrames.SEND_INTERVAL_MS] (≤ 1 fps) is converted to an upright JPEG-ready Bitmap for [onFrame]. Every
 *   other image is closed untouched, so sampling never slows the preview.
 *
 * Both are outputs of one capture session (one camera client). Attaching or detaching the preview reconfigures
 * the session; analysis keeps running without a preview (call sheet hidden). Every callback runs on this source's
 * own HandlerThread.
 */
internal class CameraFrameSource(
  context: Context,
  private val facing: String,
  private val onFrame: (Bitmap) -> Unit,
  private val onError: (String) -> Unit,
  /** The preview stream's size (sensor landscape) and whether the lens faces the owner, once chosen. */
  private val onPreviewSize: (Int, Int, Boolean) -> Unit = { _, _, _ -> },
) {
  private val app = context.applicationContext
  private val manager = app.getSystemService(CameraManager::class.java)
  private val thread = HandlerThread("live-vision-camera").apply { start() }
  private val handler = Handler(thread.looper)
  private val executor = Executor { handler.post(it) }
  private val send = FrameThrottle(VisionFrames.SEND_INTERVAL_MS)
  private var device: CameraDevice? = null
  private var session: CameraCaptureSession? = null
  private var reader: ImageReader? = null
  /** Camera-thread state: the texture the call sheet lent us and the Surface made from it for this session. */
  private var texture: SurfaceTexture? = null
  private var previewSurface: Surface? = null
  private var previewSize: Pair<Int, Int>? = null
  private var fps: Range<Int>? = null
  /** Bumped per (re)configuration so a superseded session's callbacks are ignored. */
  private var configuration = 0
  @Volatile private var stopped = false

  @SuppressLint("MissingPermission")
  fun start() {
    if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
      onError("CAMERA_PERMISSION"); return
    }
    val wanted = if (facing == "front") CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    val id = try {
      manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted }
        ?: manager.cameraIdList.firstOrNull()
    } catch (_: Exception) { null } ?: run { onError("CAMERA_UNAVAILABLE"); return }
    val characteristics = manager.getCameraCharacteristics(id)
    val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.map { it.width to it.height }.orEmpty()
    val (width, height) = VisionFrames.cameraSize(sizes) ?: run { onError("CAMERA_UNAVAILABLE"); return }
    val front = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
    val rotation = VisionFrames.cameraRotation(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, 0, front)
    val textureSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.map { it.width to it.height }.orEmpty()
    previewSize = VisionFrames.previewSize(textureSizes, width to height)
    fps = VisionFrames.previewFpsRange(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
      ?.map { it.lower to it.upper }.orEmpty())?.let { Range(it.first, it.second) }
    previewSize?.let { (w, h) -> onPreviewSize(w, h, front) }
    Log.i(TAG, "camera=$id facing=$facing analysis=${width}x$height preview=${previewSize?.let { "${it.first}x${it.second}" }} fps=$fps")
    val imageReader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2)
    reader = imageReader
    imageReader.setOnImageAvailableListener({ r ->
      val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
      try {
        if (stopped || !send.allow(SystemClock.elapsedRealtime())) return@setOnImageAvailableListener
        val raw = VisionJpeg.bitmap(image) ?: return@setOnImageAvailableListener
        onFrame(VisionJpeg.upright(raw, rotation, VisionFrames.CAMERA_WIDTH))
      } catch (_: Exception) {
        // One bad frame is skipped; the stream keeps running.
      } finally {
        image.close()
      }
    }, handler)
    try {
      manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
          if (stopped) { camera.close(); return }
          device = camera
          configure()
        }
        override fun onDisconnected(camera: CameraDevice) { camera.close(); if (!stopped) onError("CAMERA_DISCONNECTED") }
        override fun onError(camera: CameraDevice, error: Int) {
          camera.close()
          if (!stopped) onError(if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) "CAMERA_IN_USE" else "CAMERA_UNAVAILABLE")
        }
      })
    } catch (_: SecurityException) {
      onError("CAMERA_PERMISSION")
    } catch (_: Exception) {
      onError("CAMERA_UNAVAILABLE")
    }
  }

  /**
   * Lends the call sheet's TextureView texture as the preview target (null takes it back). [released] runs on
   * the camera thread once the camera no longer draws into the previous texture, so the view may free it then.
   */
  fun setPreview(next: SurfaceTexture?, released: () -> Unit = {}) {
    handler.post {
      val previous = texture
      if (previous === next) { released(); return@post }
      texture = next
      val oldSurface = previewSurface
      previewSurface = null
      if (device != null && !stopped) configure()
      // configure() closed the session that drew into the old surface; it is safe to free now.
      oldSurface?.release()
      released()
    }
  }

  private fun configure() {
    val camera = device ?: return
    val imageReader = reader ?: return
    val generation = ++configuration
    runCatching { session?.close() }
    session = null
    val surface = texture?.let { t ->
      previewSize?.let { (w, h) -> t.setDefaultBufferSize(w, h) }
      previewSurface ?: Surface(t).also { previewSurface = it }
    }
    val outputs = listOfNotNull(OutputConfiguration(imageReader.surface), surface?.let(::OutputConfiguration))
    val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
      object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(captureSession: CameraCaptureSession) {
          if (stopped || generation != configuration) { captureSession.close(); return }
          session = captureSession
          if (!repeat(camera, captureSession, imageReader, surface, fps) && fps?.upper != VisionFrames.PREVIEW_FPS_FLOOR) {
            // Some stream combinations refuse 60 fps; the preview still runs at the standard rate.
            repeat(camera, captureSession, imageReader, surface, Range(VisionFrames.PREVIEW_FPS_FLOOR, VisionFrames.PREVIEW_FPS_FLOOR)) ||
              run { onError("CAMERA_UNAVAILABLE"); false }
          }
        }
        override fun onConfigureFailed(captureSession: CameraCaptureSession) {
          if (stopped || generation != configuration) return
          if (surface != null) {
            // Never lose the model's eyes to a preview the device cannot add: analysis alone.
            Log.w(TAG, "preview stream refused; continuing with analysis only")
            texture = null; previewSurface?.release(); previewSurface = null
            configure()
          } else onError("CAMERA_UNAVAILABLE")
        }
      })
    try { camera.createCaptureSession(config) } catch (_: Exception) { onError("CAMERA_UNAVAILABLE") }
  }

  private fun repeat(camera: CameraDevice, captureSession: CameraCaptureSession, imageReader: ImageReader, surface: Surface?, range: Range<Int>?): Boolean =
    try {
      val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(imageReader.surface)
        surface?.let(::addTarget)
        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        range?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
      }.build()
      captureSession.setRepeatingRequest(request, null, handler)
      Log.i(TAG, "streaming preview=${surface != null} fps=$range")
      true
    } catch (_: Exception) { false }

  /** Idempotent; releases the camera on its own thread, then ends the thread and runs [closed] there. */
  fun stop(closed: () -> Unit = {}) {
    if (stopped) { closed(); return }
    stopped = true
    handler.post {
      runCatching { session?.close() }
      runCatching { device?.close() }
      runCatching { reader?.close() }
      runCatching { previewSurface?.release() }
      session = null; device = null; reader = null; previewSurface = null; texture = null
      closed()
      thread.quitSafely()
    }
  }

  private companion object { const val TAG = "LiveVision" }
}
