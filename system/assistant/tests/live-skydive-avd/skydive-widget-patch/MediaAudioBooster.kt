package org.agentos.agent.live.skydive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Captures and gently amplifies the phone's own media/video playback audio so the live AI model can
 * clearly hear videos played on the device (e.g., Xiaohongshu / Douyin / Bilibili) even when speaker
 * volume is low or hardware AEC suppresses speaker bleed into the microphone.
 *
 * Two tiers:
 * 1. Digital loopback (API 29+ when a [MediaProjection] is attached): uses
 *    [AudioPlaybackCaptureConfiguration] capturing `USAGE_MEDIA` / `USAGE_GAME` / `USAGE_UNKNOWN`
 *    while explicitly excluding `USAGE_ASSISTANT` (Taku's own TTS), then mixes into the 48 kHz mono
 *    upload PCM with [DIGITAL_GAIN] and a soft-clipping limiter.
 * 2. Media-aware acoustic fallback (no projection): detects active media playback via [AudioManager]
 *    and applies a gentle bounded AGC boost to quiet mic PCM while the AI itself is not speaking.
 */
internal class MediaAudioBooster(
    context: Context,
    private val rate: Int = 48_000,
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val lock = Any()

    // Lock-free-ish ring buffer of 16-bit mono PCM samples at [rate] (~200 ms capacity).
    private val ringCapacity = rate / 5
    private val ring = ShortArray(ringCapacity)
    private var readPos = 0
    private var writePos = 0
    private var available = 0

    @Volatile private var capturing = false
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    @Volatile private var lastMediaCheckMs = 0L
    @Volatile private var mediaActiveCached = false

    val isDigitalCaptureActive: Boolean
        get() = capturing

    fun isMediaPlayingNow(): Boolean = isMediaPlaybackActive()

    fun attachProjection(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        detachProjection()
        try {
            val config =
                AudioPlaybackCaptureConfiguration
                    .Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
            val format =
                AudioFormat
                    .Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = maxOf(minBuf * 2, rate / 25 * 2) // >= 40 ms
            val recorder =
                AudioRecord
                    .Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufBytes)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                Log.w(TAG, "media capture: AudioRecord failed to initialize")
                return
            }
            synchronized(lock) {
                readPos = 0
                writePos = 0
                available = 0
                audioRecord = recorder
                capturing = true
            }
            recorder.startRecording()
            val thread =
                Thread({
                    val chunk = ShortArray(rate / 100) // 10 ms mono
                    try {
                        while (capturing) {
                            val read = recorder.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                            if (read <= 0) {
                                if (read < 0) break
                                continue
                            }
                            synchronized(lock) {
                                for (i in 0 until read) {
                                    ring[writePos] = chunk[i]
                                    writePos = (writePos + 1) % ringCapacity
                                    if (available < ringCapacity) {
                                        available++
                                    } else {
                                        readPos = (readPos + 1) % ringCapacity
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "media capture loop ended: ${e.javaClass.simpleName}")
                    } finally {
                        capturing = false
                    }
                }, "taku-live-media-capture")
            thread.isDaemon = true
            captureThread = thread
            thread.start()
            Log.i(TAG, "media capture: digital playback capture attached (${rate}Hz, gain=${DIGITAL_GAIN}x)")
        } catch (e: SecurityException) {
            Log.w(TAG, "media capture: permission denied", e)
        } catch (e: Exception) {
            Log.w(TAG, "media capture: failed to start (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    fun detachProjection() {
        val rec: AudioRecord?
        val thread: Thread?
        synchronized(lock) {
            capturing = false
            rec = audioRecord
            audioRecord = null
            thread = captureThread
            captureThread = null
            readPos = 0
            writePos = 0
            available = 0
        }
        runCatching { rec?.stop() }
        runCatching { thread?.join(150) }
        runCatching { rec?.release() }
    }

    /**
     * Mixes amplified playback audio (or applies media-aware acoustic gain when no digital capture
     * is active) into the 16-bit little-endian mono PCM [buffer].
     *
     * Must ONLY be called when AI TTS is NOT speaking so it never interferes with barge-in detection.
     */
    fun mixInto(
        buffer: ByteBuffer,
        bytes: Int,
        speaking: Boolean,
    ) {
        val end = minOf(bytes, buffer.limit())
        val samples = end / 2
        if (samples <= 0) return

        if (speaking) {
            // Drain captured media samples while TTS speaks so stale audio doesn't replay afterwards.
            if (capturing) {
                synchronized(lock) {
                    val drop = minOf(available, samples)
                    readPos = (readPos + drop) % ringCapacity
                    available -= drop
                }
            }
            return
        }

        if (capturing) {
            val mixed = mixDigitalPlayback(buffer, samples)
            if (mixed) return
        }

        // Fallback when MediaProjection is not active: gently lift quiet speaker playback picked up by mic.
        if (isMediaPlaybackActive()) {
            applyAcousticMediaBoost(buffer, samples)
        }
    }

    private fun mixDigitalPlayback(
        buffer: ByteBuffer,
        samples: Int,
    ): Boolean {
        var mediaHasSignal = false
        synchronized(lock) {
            if (available == 0) return false
            val count = minOf(samples, available)
            for (i in 0 until count) {
                val mediaSample = ring[readPos].toInt()
                readPos = (readPos + 1) % ringCapacity
                available--
                if (abs(mediaSample) > 8) mediaHasSignal = true
                val idx = i * 2
                val micSample = (buffer.get(idx).toInt() and 0xff) or (buffer.get(idx + 1).toInt() shl 8)
                val boostedMedia = mediaSample * DIGITAL_GAIN
                val combined = softClip(micSample + boostedMedia)
                buffer.put(idx, combined.toByte())
                buffer.put(idx + 1, (combined shr 8).toByte())
            }
        }
        return mediaHasSignal
    }

    private fun isMediaPlaybackActive(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMediaCheckMs < MEDIA_CHECK_INTERVAL_MS) return mediaActiveCached
        lastMediaCheckMs = now
        val active =
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val configs = audioManager.activePlaybackConfigurations
                    configs.any { cfg ->
                        val usage = cfg.audioAttributes.usage
                        usage == AudioAttributes.USAGE_MEDIA ||
                            usage == AudioAttributes.USAGE_GAME ||
                            usage == AudioAttributes.USAGE_UNKNOWN
                    } || audioManager.isMusicActive
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isMusicActive
                }
            }.getOrDefault(false)
        mediaActiveCached = active
        return active
    }

    private fun applyAcousticMediaBoost(
        buffer: ByteBuffer,
        samples: Int,
    ) {
        var power = 0.0
        for (i in 0 until samples) {
            val idx = i * 2
            val s = ((buffer.get(idx).toInt() and 0xff) or (buffer.get(idx + 1).toInt() shl 8)).toDouble()
            power += s * s
        }
        val rms = sqrt(power / samples)
        // Skip near-silence noise floor and skip already-loud close-mic speech.
        if (rms < ACOUSTIC_MIN_RMS || rms >= ACOUSTIC_TARGET_RMS) return
        val gain = (ACOUSTIC_TARGET_RMS / rms).coerceIn(1.0, ACOUSTIC_MAX_GAIN)
        for (i in 0 until samples) {
            val idx = i * 2
            val micSample = (buffer.get(idx).toInt() and 0xff) or (buffer.get(idx + 1).toInt() shl 8)
            val out = softClip(micSample * gain)
            buffer.put(idx, out.toByte())
            buffer.put(idx + 1, (out shr 8).toByte())
        }
    }

    companion object {
        private const val TAG = "TakuLive"

        /** Amplifies phone media audio (~+5.3 dB) with soft-clip protection so quiet video voices stay crisp. */
        internal const val DIGITAL_GAIN = 1.85
        private const val ACOUSTIC_MIN_RMS = 90.0
        private const val ACOUSTIC_TARGET_RMS = 2_400.0
        private const val ACOUSTIC_MAX_GAIN = 2.4
        private const val MEDIA_CHECK_INTERVAL_MS = 400L

        /** Smooth soft limiter preventing harsh 16-bit wrap/clipping distortion. */
        internal fun softClip(value: Double): Int {
            val absV = abs(value)
            if (absV <= 28_000.0) return value.toInt()
            val sign = if (value < 0) -1.0 else 1.0
            val excess = absV - 28_000.0
            val compressed = 28_000.0 + (4_767.0 * excess) / (excess + 6_000.0)
            return (sign * compressed).toInt().coerceIn(-32_768, 32_767)
        }
    }
}
