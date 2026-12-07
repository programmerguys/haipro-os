package org.agentos.agent.home.vision

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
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
import java.util.concurrent.Executor

/**
 * Camera2 stream for Live Talk: one YUV ImageReader (no preview surface, so no second camera
 * client is needed for the call sheet's preview), sampled at [VisionFrames.PREVIEW_INTERVAL_MS]
 * for the local preview and at [VisionFrames.SEND_INTERVAL_MS] for the model.
 *
 * Every callback runs on this source's own HandlerThread; [onFrame] gets an upright Bitmap at most
 * [VisionFrames.CAMERA_WIDTH] wide plus whether it is due to be sent.
 */
internal class CameraFrameSource(
  context: Context,
  private val facing: String,
  private val onFrame: (Bitmap, Boolean) -> Unit,
  private val onError: (String) -> Unit,
) {
  private val app = context.applicationContext
  private val manager = app.getSystemService(CameraManager::class.java)
  private val thread = HandlerThread("live-vision-camera").apply { start() }
  private val handler = Handler(thread.looper)
  private val executor = Executor { handler.post(it) }
  private val preview = FrameThrottle(VisionFrames.PREVIEW_INTERVAL_MS)
  private val send = FrameThrottle(VisionFrames.SEND_INTERVAL_MS)
  private var device: CameraDevice? = null
  private var session: CameraCaptureSession? = null
  private var reader: ImageReader? = null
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
    val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
      ?.getOutputSizes(ImageFormat.YUV_420_888)?.map { it.width to it.height }.orEmpty()
    val (width, height) = VisionFrames.cameraSize(sizes) ?: run { onError("CAMERA_UNAVAILABLE"); return }
    val front = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
    val rotation = VisionFrames.cameraRotation(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, 0, front)
    val imageReader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2)
    reader = imageReader
    imageReader.setOnImageAvailableListener({ r ->
      val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
      try {
        if (stopped) return@setOnImageAvailableListener
        val now = SystemClock.elapsedRealtime()
        val due = send.allow(now)
        if (!due && !preview.allow(now)) return@setOnImageAvailableListener
        val raw = VisionJpeg.bitmap(image) ?: return@setOnImageAvailableListener
        onFrame(VisionJpeg.upright(raw, rotation, VisionFrames.CAMERA_WIDTH), due)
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
          configure(camera, imageReader)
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

  private fun configure(camera: CameraDevice, imageReader: ImageReader) {
    val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(imageReader.surface)), executor,
      object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(captureSession: CameraCaptureSession) {
          if (stopped) { captureSession.close(); return }
          session = captureSession
          try {
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
              addTarget(imageReader.surface)
              set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            }.build()
            captureSession.setRepeatingRequest(request, null, handler)
          } catch (_: Exception) {
            onError("CAMERA_UNAVAILABLE")
          }
        }
        override fun onConfigureFailed(captureSession: CameraCaptureSession) { if (!stopped) onError("CAMERA_UNAVAILABLE") }
      })
    try { camera.createCaptureSession(config) } catch (_: Exception) { onError("CAMERA_UNAVAILABLE") }
  }

  /** Idempotent; releases the camera on its own thread, then ends the thread. */
  fun stop() {
    if (stopped) return
    stopped = true
    handler.post {
      runCatching { session?.close() }
      runCatching { device?.close() }
      runCatching { reader?.close() }
      session = null; device = null; reader = null
      thread.quitSafely()
    }
  }
}
