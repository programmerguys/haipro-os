package org.agentos.agent.home.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import java.io.ByteArrayOutputStream

/** Bitmap and JPEG conversions for the capture threads (never the main thread). */
internal object VisionJpeg {
  /** JPEG under [VisionFrames.MAX_FRAME_BYTES], lowering quality from [quality]; null if it never fits. */
  fun encode(bitmap: Bitmap, quality: Int): ByteArray? {
    var q: Int? = quality
    val out = ByteArrayOutputStream(64 * 1024)
    while (q != null) {
      out.reset()
      if (!bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)) return null
      if (out.size() <= VisionFrames.MAX_FRAME_BYTES) return out.toByteArray()
      q = VisionFrames.lowerQuality(q)
    }
    return null
  }

  /** [source] rotated clockwise by [degrees] and scaled to at most [maxWidth] wide. */
  fun upright(source: Bitmap, degrees: Int, maxWidth: Int): Bitmap {
    val rotatedWidth = if (degrees % 180 == 0) source.width else source.height
    val rotatedHeight = if (degrees % 180 == 0) source.height else source.width
    val (w, h) = VisionFrames.scaled(rotatedWidth, rotatedHeight, maxWidth)
    if (degrees == 0 && w == source.width && h == source.height) return source
    val matrix = Matrix().apply {
      postRotate(degrees.toFloat())
      postScale(w.toFloat() / rotatedWidth, h.toFloat() / rotatedHeight)
    }
    return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
  }

  /** A YUV_420_888 camera image as a Bitmap (via NV21 → JPEG decode; ≤5 fps, so the cost is fine). */
  fun bitmap(image: Image): Bitmap? {
    val nv21 = nv21(image)
    val out = ByteArrayOutputStream(nv21.size / 4)
    if (!YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        .compressToJpeg(Rect(0, 0, image.width, image.height), 85, out)) return null
    val bytes = out.toByteArray()
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
  }

  /** YUV_420_888 planes (any row/pixel stride) packed as NV21 (Y then interleaved V/U). */
  private fun nv21(image: Image): ByteArray {
    val width = image.width
    val height = image.height
    val out = ByteArray(width * height * 3 / 2)
    val y = image.planes[0]
    val yBuffer = y.buffer
    var position = 0
    for (row in 0 until height) {
      val rowStart = row * y.rowStride
      if (y.pixelStride == 1) {
        yBuffer.position(rowStart)
        yBuffer.get(out, position, width)
        position += width
      } else {
        for (col in 0 until width) out[position++] = yBuffer.get(rowStart + col * y.pixelStride)
      }
    }
    val u = image.planes[1]
    val v = image.planes[2]
    val uBuffer = u.buffer
    val vBuffer = v.buffer
    for (row in 0 until height / 2) {
      for (col in 0 until width / 2) {
        val vIndex = row * v.rowStride + col * v.pixelStride
        val uIndex = row * u.rowStride + col * u.pixelStride
        out[position++] = vBuffer.get(vIndex)
        out[position++] = uBuffer.get(uIndex)
      }
    }
    return out
  }
}
