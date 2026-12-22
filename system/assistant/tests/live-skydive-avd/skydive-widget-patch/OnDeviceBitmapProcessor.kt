package org.agentos.agent.live.skydive

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * Android native Bitmap processor for Stage 2 screen-cutout patching.
 * Always converts HARDWARE bitmaps cleanly when needed and eagerly recycles all intermediates
 * to avoid OOM on high-resolution devices like Pixel 9 (1080×2424).
 */
internal object OnDeviceBitmapProcessor {
    data class VisionPrepResult(
        val jpegBytes: ByteArray,
        val width: Int,
        val height: Int,
        val prepMs: Long,
    )

    data class CropResult(
        val images: Map<String, String>,
        val sizes: Map<String, Int>,
        val missing: List<String>,
        val cropMs: Long,
    )

    /** Ensures a software-readable ARGB_8888 bitmap; recycles [source] if a copy is made. */
    fun toSoftwareBitmap(source: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT >= 26 && source.config == Bitmap.Config.HARDWARE) {
            val copy = source.copy(Bitmap.Config.ARGB_8888, false)
            source.recycle()
            return checkNotNull(copy) { "Failed to copy hardware bitmap to software ARGB_8888" }
        }
        return source
    }

    /** Proportionally scales [source] to max edge 1280px and compresses JPEG q75 without recycling [source]. */
    fun prepareVisionJpeg(
        source: Bitmap,
        maxEdge: Int = OnDeviceWidgetProtocol.VISION_MAX_EDGE,
        quality: Int = OnDeviceWidgetProtocol.VISION_JPEG_QUALITY,
    ): VisionPrepResult {
        val t0 = SystemClock.elapsedRealtime()
        val (targetW, targetH) = OnDeviceWidgetProtocol.computeScaledSize(source.width, source.height, maxEdge)
        val scaled = if (targetW != source.width || targetH != source.height) {
            Bitmap.createScaledBitmap(source, targetW, targetH, true)
        } else {
            source
        }
        val out = ByteArrayOutputStream(64 * 1024)
        try {
            check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "JPEG compression failed" }
            return VisionPrepResult(
                jpegBytes = out.toByteArray(),
                width = targetW,
                height = targetH,
                prepMs = SystemClock.elapsedRealtime() - t0,
            )
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    /**
     * Crops each `[id -> [ymin, xmin, ymax, xmax]]` slot from the full-resolution [source],
     * scales down to max edge 280px JPEG q80 (~10–25KB), and recycles every intermediate bitmap immediately.
     * Does NOT recycle [source]; caller owns [source] lifecycle.
     */
    fun cropSlots(
        source: Bitmap,
        boxes: List<Pair<String, IntArray>>,
        maxEdge: Int = OnDeviceWidgetProtocol.SLOT_CROP_MAX_EDGE,
        quality: Int = OnDeviceWidgetProtocol.SLOT_CROP_QUALITY,
    ): CropResult {
        val t0 = SystemClock.elapsedRealtime()
        val images = LinkedHashMap<String, String>()
        val sizes = LinkedHashMap<String, Int>()
        val missing = ArrayList<String>()
        val imgW = source.width
        val imgH = source.height

        for ((id, box) in boxes) {
            val rect = OnDeviceWidgetProtocol.computeCropRect(imgW, imgH, box)
            if (rect == null) {
                missing.add(id)
                continue
            }
            var crop: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                crop = Bitmap.createBitmap(source, rect[0], rect[1], rect[2], rect[3])
                val (tw, th) = OnDeviceWidgetProtocol.computeScaledSize(crop.width, crop.height, maxEdge)
                scaled = if (tw != crop.width || th != crop.height) {
                    Bitmap.createScaledBitmap(crop, tw, th, true)
                } else {
                    crop
                }
                val out = ByteArrayOutputStream(16 * 1024)
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    missing.add(id)
                    continue
                }
                val raw = out.toByteArray()
                sizes[id] = raw.size
                images[id] = "data:image/jpeg;base64," + Base64.encodeToString(raw, Base64.NO_WRAP)
            } catch (_: Exception) {
                missing.add(id)
            } finally {
                if (scaled != null && scaled !== crop && !scaled.isRecycled) scaled.recycle()
                if (crop != null && !crop.isRecycled) crop.recycle()
            }
        }

        return CropResult(
            images = images,
            sizes = sizes,
            missing = missing,
            cropMs = SystemClock.elapsedRealtime() - t0,
        )
    }
}
