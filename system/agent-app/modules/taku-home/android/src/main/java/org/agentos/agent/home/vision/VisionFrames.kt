package org.agentos.agent.home.vision

/**
 * The frame budget shared by camera and screen capture. Pure arithmetic so it is JVM-testable;
 * the Bitmap/JPEG work that applies it lives in [VisionJpeg].
 */
internal object VisionFrames {
  /** Camera frames are scaled to this width (aspect kept) before JPEG encoding. */
  const val CAMERA_WIDTH = 640
  /** Screen frames: long enough to read UI text, short enough to stay inside one binder call. */
  const val SCREEN_WIDTH = 720
  /** At most one frame per second leaves the device for either source. */
  const val SEND_INTERVAL_MS = 1_000L
  /**
   * The local camera preview is the camera's own hardware stream into a TextureView, never the sampled frames:
   * it runs at [PREVIEW_FPS] when the lens offers it (else the best ≥ [PREVIEW_FPS_FLOOR] range), independent of
   * the ≤ 1 fps the model receives.
   */
  const val PREVIEW_FPS = 60
  const val PREVIEW_FPS_FLOOR = 30
  /** Longest edge of the preview stream: 1080p is sharp full-screen and cheap at 60 fps. */
  const val PREVIEW_MAX_LONG = 1920
  const val PREVIEW_MAX_SHORT = 1080
  /** Hard cap per frame; a frame that cannot reach it at [MIN_QUALITY] is dropped, not sent. */
  const val MAX_FRAME_BYTES = 256 * 1024
  const val CAMERA_QUALITY = 70
  const val SCREEN_QUALITY = 65
  const val MIN_QUALITY = 30

  val MODES = setOf("off", "camera", "screen")
  val FACINGS = setOf("front", "back")

  /** Output size scaled down to [maxWidth] (never up), even dimensions for the encoder. */
  fun scaled(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
    require(width > 0 && height > 0)
    if (width <= maxWidth) return even(width) to even(height)
    val h = Math.round(height.toDouble() * maxWidth / width).toInt()
    return even(maxWidth) to even(h.coerceAtLeast(2))
  }

  private fun even(value: Int) = (value and 1.inv()).coerceAtLeast(2)

  /**
   * The camera stream size to request: the smallest whose long edge still covers [target] after
   * rotation, else the largest available. Sensor sizes are landscape (`w ≥ h`).
   */
  fun cameraSize(sizes: List<Pair<Int, Int>>, target: Int = CAMERA_WIDTH): Pair<Int, Int>? {
    if (sizes.isEmpty()) return null
    val covering = sizes.filter { maxOf(it.first, it.second) >= target }
    return covering.minByOrNull { it.first.toLong() * it.second } ?: sizes.maxByOrNull { it.first.toLong() * it.second }
  }

  /**
   * The AE target range for the preview: a fixed [PREVIEW_FPS] range first, then the range reaching it with the
   * highest floor, then a fixed [PREVIEW_FPS_FLOOR], then the highest available. Null if the lens lists none.
   */
  fun previewFpsRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? {
    if (ranges.isEmpty()) return null
    ranges.firstOrNull { it.first == PREVIEW_FPS && it.second == PREVIEW_FPS }?.let { return it }
    ranges.filter { it.second == PREVIEW_FPS }.maxByOrNull { it.first }?.let { return it }
    ranges.firstOrNull { it.first == PREVIEW_FPS_FLOOR && it.second == PREVIEW_FPS_FLOOR }?.let { return it }
    return ranges.filter { it.second <= PREVIEW_FPS }.maxWithOrNull(compareBy({ it.second }, { it.first }))
      ?: ranges.minByOrNull { it.second }
  }

  /**
   * The preview stream size (sensor landscape `w ≥ h`): the largest within [PREVIEW_MAX_LONG]×[PREVIEW_MAX_SHORT]
   * matching [aspect] (the analysis stream's, so both crop alike), else the largest within bounds.
   */
  fun previewSize(sizes: List<Pair<Int, Int>>, aspect: Pair<Int, Int>? = null): Pair<Int, Int>? {
    val bounded = sizes.filter { maxOf(it.first, it.second) <= PREVIEW_MAX_LONG && minOf(it.first, it.second) <= PREVIEW_MAX_SHORT }
    if (bounded.isEmpty()) return sizes.minByOrNull { it.first.toLong() * it.second }
    val matching = aspect?.let { a -> bounded.filter { it.first.toLong() * a.second == it.second.toLong() * a.first } }.orEmpty()
    return (matching.ifEmpty { bounded }).maxByOrNull { it.first.toLong() * it.second }
  }

  /**
   * TextureView scale (x, y around the centre) that shows a [bufferWidth]×[bufferHeight] landscape camera stream
   * centre-cropped and undistorted in a portrait [viewWidth]×[viewHeight] view. The camera already rotates the
   * buffer upright (and mirrors the front lens); TextureView only stretches it to the view, which this undoes.
   */
  fun centerCrop(viewWidth: Int, viewHeight: Int, bufferWidth: Int, bufferHeight: Int, rotated: Boolean = true): Pair<Float, Float> {
    if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return 1f to 1f
    val contentWidth = (if (rotated) bufferHeight else bufferWidth).toFloat()
    val contentHeight = (if (rotated) bufferWidth else bufferHeight).toFloat()
    val scale = maxOf(viewWidth / contentWidth, viewHeight / contentHeight)
    return (contentWidth * scale / viewWidth) to (contentHeight * scale / viewHeight)
  }

  /** Next JPEG quality to try when a frame is over [MAX_FRAME_BYTES]; null once at the floor. */
  fun lowerQuality(quality: Int): Int? = if (quality <= MIN_QUALITY) null else maxOf(MIN_QUALITY, quality - 15)

  /**
   * Clockwise degrees that make a camera frame upright, the `JPEG_ORIENTATION` formula from the
   * Camera2 docs: [deviceOrientation] is the device's clockwise rotation from natural portrait.
   */
  fun cameraRotation(sensorOrientation: Int, deviceOrientation: Int, front: Boolean): Int {
    val s = ((sensorOrientation % 360) + 360) % 360
    val d = ((deviceOrientation % 360) + 360) % 360
    return if (front) (s - d + 360) % 360 else (s + d) % 360
  }
}

/** Lets one event through per [intervalMs]; monotonic clock supplied by the caller. */
internal class FrameThrottle(private val intervalMs: Long) {
  private var last = Long.MIN_VALUE
  fun allow(nowMs: Long): Boolean {
    if (last != Long.MIN_VALUE && nowMs - last < intervalMs) return false
    last = nowMs
    return true
  }
  fun reset() { last = Long.MIN_VALUE }
}
