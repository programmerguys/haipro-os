package org.agentos.agent.home.vision

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The call sheet's full-bleed camera view: a TextureView the running Live Talk camera draws into directly
 * (hardware stream at up to 60 fps, see [CameraFrameSource]) — never the ≤ 1 fps frames the model receives,
 * never the JS bridge, never a second camera client. The camera mirrors the front lens for preview surfaces
 * itself; this view only centre-crops the stream to its own aspect.
 */
class LiveVisionPreviewView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val texture = TextureView(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
  private var scope: CoroutineScope? = null
  private var watch: Job? = null
  private var stream: LiveVision.Preview? = null
  private var frames = 0
  private var frameWindowStart = 0L

  init {
    addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
      override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        LiveVision.attachPreview(surface)
        crop()
      }
      override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = crop()
      override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        // Freed only once the camera stopped drawing into it.
        LiveVision.detachPreview(surface) { surface.release() }
        return false
      }
      override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = countFrame()
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    val next = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    scope = next
    watch = next.launch {
      LiveVision.preview.collect { preview ->
        stream = preview
        crop()
      }
    }
  }

  override fun onDetachedFromWindow() {
    watch?.cancel(); watch = null
    scope?.cancel(); scope = null
    super.onDetachedFromWindow()
  }

  private fun crop() {
    val preview = stream ?: return
    val width = texture.width
    val height = texture.height
    // The device is portrait while the stream is sensor landscape: the camera has already rotated the content.
    val (sx, sy) = VisionFrames.centerCrop(width, height, preview.width, preview.height, rotated = height >= width)
    texture.setTransform(Matrix().apply { setScale(sx, sy, width / 2f, height / 2f) })
  }

  /** Logs the delivered preview rate every few seconds so device checks can confirm the high-refresh stream. */
  private fun countFrame() {
    val now = SystemClock.elapsedRealtime()
    if (frameWindowStart == 0L) frameWindowStart = now
    frames++
    val elapsed = now - frameWindowStart
    if (elapsed >= FPS_LOG_WINDOW_MS) {
      Log.i("LiveVision", "previewFps=${"%.1f".format(frames * 1000.0 / elapsed)} stream=${stream?.width}x${stream?.height}")
      frames = 0; frameWindowStart = now
    }
  }

  private companion object { const val FPS_LOG_WINDOW_MS = 5_000L }
}
