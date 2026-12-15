package org.agentos.agent.home.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The single owner of Live Talk's eyes: which source runs (camera / screen / none), which camera,
 * and for which Live Talk session. Exactly one source runs at a time; switching stops the old one
 * first so the camera is never held while the screen is shared, and every path that ends the call
 * (hang-up, session replaced, provider failure) goes through [stop].
 */
object LiveVision {
  data class State(
    val mode: String = "off",
    val facing: String = "back",
    /** The Live Talk snapshot session these frames belong to. */
    val sessionId: String? = null,
    val frames: Long = 0,
    val dropped: Long = 0,
    val error: String? = null,
  ) {
    fun json(): Map<String, Any?> = mapOf(
      "mode" to mode, "facing" to facing, "sessionId" to sessionId, "frames" to frames, "dropped" to dropped,
      "error" to error, "transport" to LiveFrameChannel.attached,
    )
  }

  private val flow = MutableStateFlow(State())
  val state: StateFlow<State> = flow.asStateFlow()
  /** The running camera's preview stream (sensor landscape) for the call sheet's centre-crop; null when off. */
  data class Preview(val width: Int, val height: Int, val front: Boolean)
  private val previewFlow = MutableStateFlow<Preview?>(null)
  val preview: StateFlow<Preview?> = previewFlow.asStateFlow()
  /** The call sheet's TextureView texture, lent to whichever camera runs; main thread. */
  private var previewTexture: SurfaceTexture? = null
  /** Cameras still letting go of the texture; a new camera connects to it only after they have (main thread). */
  private var closingCameras = 0
  private val main = android.os.Handler(android.os.Looper.getMainLooper())

  private var camera: CameraFrameSource? = null
  /** Bumped per screen share so a finished projection's late callbacks cannot end a newer one. */
  private var screenGeneration = 0
  private var app: Context? = null

  /** Main thread. Starts the camera (or switches lens); stops any screen share first. */
  fun startCamera(context: Context, sessionId: String, facing: String) {
    require(facing in VisionFrames.FACINGS)
    val current = flow.value
    if (current.mode == "camera" && current.facing == facing && current.sessionId == sessionId && camera != null) return
    stopSources(context)
    app = context.applicationContext
    flow.value = current.copy(mode = "camera", facing = facing, sessionId = sessionId, error = null,
      frames = if (current.sessionId == sessionId) current.frames else 0, dropped = if (current.sessionId == sessionId) current.dropped else 0)
    val source = CameraFrameSource(context, facing, ::cameraFrame, ::cameraFailed) { width, height, front ->
      previewFlow.value = Preview(width, height, front)
    }
    camera = source
    source.start()
    lendPreview(source)
  }

  /** Main thread, after the user granted MediaProjection consent. */
  fun startScreen(context: Context, sessionId: String, resultCode: Int, data: android.content.Intent) {
    stopSources(context)
    app = context.applicationContext
    val current = flow.value
    flow.value = current.copy(mode = "screen", sessionId = sessionId, error = null,
      frames = if (current.sessionId == sessionId) current.frames else 0, dropped = if (current.sessionId == sessionId) current.dropped else 0)
    ScreenVisionService.start(context, resultCode, data, ++screenGeneration)
  }

  /** Back to voice only; keeps the chosen lens for the next camera start. */
  fun stop(context: Context?, error: String? = null) {
    stopSources(context ?: app)
    flow.update { it.copy(mode = "off", error = error) }
  }

  /** The call ended: forget the session as well. */
  fun end(context: Context?) {
    stopSources(context ?: app)
    flow.update { State(facing = it.facing) }
  }

  /** Main thread: the call sheet's preview texture is ready; the running (or next) camera draws into it at full rate. */
  fun attachPreview(texture: SurfaceTexture) {
    previewTexture = texture
    camera?.let(::lendPreview)
  }

  /** A SurfaceTexture takes one producer at a time: wait for a closing camera to disconnect first. */
  private fun lendPreview(source: CameraFrameSource) {
    if (closingCameras > 0) return
    previewTexture?.let { source.setPreview(it) }
  }

  /**
   * Main thread: the call sheet's texture is going away. [release] runs once no camera draws into it (on the
   * camera thread, or at once when none runs), so the view frees the texture only after the camera let go.
   */
  fun detachPreview(texture: SurfaceTexture, release: () -> Unit) {
    if (previewTexture !== texture) { release(); return }
    previewTexture = null
    camera?.setPreview(null, release) ?: release()
  }

  private fun stopSources(context: Context?) {
    camera?.let { closing ->
      closingCameras++
      closing.stop {
        main.post {
          closingCameras--
          if (closingCameras == 0) camera?.let(::lendPreview)
        }
      }
    }
    camera = null
    previewFlow.value = null
    if (flow.value.mode == "screen") context?.let(ScreenVisionService::stop)
  }

  /** One ≤ 1 fps analysis frame (camera thread); the preview never passes through here. */
  private fun cameraFrame(bitmap: Bitmap) {
    if (flow.value.mode != "camera") return
    send("camera", VisionJpeg.encode(bitmap, VisionFrames.CAMERA_QUALITY))
  }

  private fun cameraFailed(code: String) {
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      if (flow.value.mode == "camera") stop(app, code)
    }
  }

  internal fun screenFrame(generation: Int, jpeg: ByteArray) {
    if (flow.value.mode == "screen" && generation == screenGeneration) send("screen", jpeg)
  }

  /** The projection ended (user stop, consent denied, or failure); [generation] null = current. */
  internal fun screenEnded(generation: Int?, error: String?) {
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      if (generation != null && generation != screenGeneration) return@post
      flow.update { if (it.mode == "screen") it.copy(mode = "off", error = error) else it }
    }
  }

  private fun send(source: String, jpeg: ByteArray?) {
    val sent = jpeg != null && LiveFrameChannel.publish(source, jpeg)
    flow.update { if (sent) it.copy(frames = it.frames + 1) else it.copy(dropped = it.dropped + 1) }
  }
}
