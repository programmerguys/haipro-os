package org.agentos.agent.home.vision

import android.content.Context
import android.graphics.Bitmap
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
  private val previewFlow = MutableStateFlow<Bitmap?>(null)
  /** Latest upright camera frame for the call sheet's native preview; null when the camera is off. */
  val preview: StateFlow<Bitmap?> = previewFlow.asStateFlow()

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
    val source = CameraFrameSource(context, facing, { bitmap, due -> cameraFrame(bitmap, due) }, ::cameraFailed)
    camera = source
    source.start()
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

  private fun stopSources(context: Context?) {
    camera?.stop()
    camera = null
    previewFlow.value = null
    if (flow.value.mode == "screen") context?.let(ScreenVisionService::stop)
  }

  private fun cameraFrame(bitmap: Bitmap, due: Boolean) {
    if (flow.value.mode != "camera") return
    previewFlow.value = bitmap
    if (due) send("camera", VisionJpeg.encode(bitmap, VisionFrames.CAMERA_QUALITY))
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
