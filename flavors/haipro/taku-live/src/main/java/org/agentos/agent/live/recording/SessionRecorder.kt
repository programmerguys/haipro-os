package org.agentos.agent.live.recording

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.annotation.RequiresApi
import org.agentos.agent.live.skydive.SoundTap
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Films one session: the whole screen with everything drawn on it, and what the session's own microphone hears. One thread
 * does all the work and a failure ends only the film, never the session.
 */
internal class SessionRecorder private constructor(
    private val context: Context,
    /** Null when the session's microphone belongs to another process. */
    private val sound: SoundTap?,
    /** From [FilmConsent], good for one film. */
    private val consent: Intent,
    onState: (RecordingState) -> Unit,
) {
    private val file = RecordingFile(onState)

    @Volatile private var running = true
    @Volatile private var keep = true

    /** From the status bar, or by Android when the phone was locked. */
    @Volatile private var stopped = false
    private var startedAt = 0L

    /** Returns at once. [keep]: false for a session that never began. The state tells how it ended. */
    fun stop(keep: Boolean) {
        this.keep = keep
        running = false
    }

    @RequiresApi(30)
    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var problem: String? = null
        var playable = false
        try {
            // Later ones may belong to a session whose film is still being completed.
            if (cleaned.compareAndSet(false, true)) GalleryEntry.removeUnfinished(context)
            if (GalleryEntry.freeBytes() < LEAST_FREE_TO_START) throw Unfilmed("手机存储空间不足")
            val entry = GalleryEntry.create(context, RecordingFile.name(LocalDateTime.now()))
            file.created(entry)
            playable = film(entry.file.fileDescriptor) { problem = it }
        } catch (expected: Unfilmed) {
            problem = expected.message
        } catch (refused: SecurityException) {
            Log.w("TakuLive", "recording: refused", refused)
            problem = "系统不允许录屏"
        } catch (unexpected: Exception) {
            Log.w("TakuLive", "recording: failed", unexpected)
            problem = "录制出错"
        }
        if (keep) file.ended(playable, problem) else file.dropped()
    }

    private class Unfilmed(
        reason: String,
    ) : Exception(reason)

    /** True when the file is complete. [onCut]: it ended before the session did. */
    @RequiresApi(30)
    private fun film(
        target: FileDescriptor,
        onCut: (String) -> Unit,
    ): Boolean {
        val size = size()
        val closing = ArrayDeque<() -> Unit>()
        startedAt = System.nanoTime()
        val writer = Mp4Writer(Mp4Container(target))
        try {
            val projection = projection().also { closing.addFirst(it::stop) }
            val mixer = SoundMixer(startedAt)
            val picture = Encoder(Track.PICTURE, pictureFormat(size), writer).also { closing.addFirst(it::release) }
            val surface = picture.codec.createInputSurface().also { closing.addFirst(it::release) }
            val voice =
                try {
                    Encoder(Track.SOUND, soundFormat(), writer).also { closing.addFirst(it::release) }
                } catch (unavailable: Exception) {
                    Log.w("TakuLive", "recording: no sound", unavailable)
                    writer.without(Track.SOUND)
                    null
                }
            picture.codec.start()
            voice?.codec?.start()
            closing.addFirst(listen(mixer))
            val display = mirror(projection, size, surface)
            closing.addFirst(display::release)
            file.running()
            Log.i("TakuLive", "recording: started")

            var checkedAt = startedAt
            while (running) {
                picture.drain(WAIT_MICROS)
                voice?.speak(mixer, System.nanoTime() - SoundMixer.LAG_NANOS)
                if (stopped) {
                    // The end of the session also ends the service, and Android the projection with it.
                    if (running) onCut("录屏被系统或你停止")
                    break
                }
                val now = System.nanoTime()
                if (now - checkedAt < CHECK_NANOS) continue
                checkedAt = now
                val cut =
                    when {
                        GalleryEntry.freeBytes() < LEAST_FREE -> "手机存储空间不足，录屏提前结束"
                        writer.bytes > MOST_BYTES -> "录屏已到单个文件的上限，提前结束"
                        else -> null
                    }
                if (cut != null) {
                    onCut(cut)
                    break
                }
            }

            file.saving()
            val until = System.nanoTime()
            display.release()
            picture.codec.signalEndOfInputStream()
            voice?.speak(mixer, until)
            voice?.finish(mixer.position)
            val deadline = until + FINISH_NANOS
            while (System.nanoTime() < deadline && !(picture.ended && voice?.ended != false)) {
                if (!picture.ended) picture.drain(WAIT_MICROS)
                if (voice?.ended == false) voice.drain(WAIT_MICROS)
            }
            val complete = writer.close(micros(until))
            Log.i("TakuLive", "recording: ${NANOSECONDS.toSeconds(until - startedAt)} s, ${writer.bytes / 1_000} kB, complete=$complete")
            return complete
        } catch (broken: Exception) {
            if (!runCatching { writer.close(micros(System.nanoTime())) }.getOrDefault(false)) throw broken
            Log.w("TakuLive", "recording: cut short", broken)
            onCut("录制出错，录屏提前结束")
            return true
        } finally {
            closing.forEach { runCatching(it) }
        }
    }

    private fun micros(nanos: Long) = NANOSECONDS.toMicros(nanos - startedAt)

    /** The result disconnects it again. */
    private fun listen(mixer: SoundMixer): () -> Unit {
        if (sound != null) {
            val microphone = mixer.Source(sound.rate)
            sound.sink = { pcm, bytes -> microphone.write(pcm, bytes, System.nanoTime()) }
        }
        return { sound?.sink = null }
    }

    private fun projection(): MediaProjection {
        val projection =
            context.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent)
                ?: throw Unfilmed("没有录屏授权")
        // Android 14 wants this before the display.
        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stopped = true
                }
            },
            Handler(Looper.getMainLooper()),
        )
        return projection
    }

    private class Size(
        val width: Int,
        val height: Int,
        val density: Int,
    )

    private fun size(): Size {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val mode = display.mode
        val scale = minOf(1.0, SHORT_EDGE.toDouble() / minOf(mode.physicalWidth, mode.physicalHeight))
        // The encoder only takes even sizes.
        fun fit(edge: Int) = (edge * scale / 2).roundToInt() * 2
        val lying = display.rotation % 2 == 1
        return Size(
            fit(if (lying) mode.physicalHeight else mode.physicalWidth),
            fit(if (lying) mode.physicalWidth else mode.physicalHeight),
            context.resources.configuration.densityDpi,
        )
    }

    /** Protected windows stay black, as in every recording. */
    private fun mirror(
        projection: MediaProjection,
        size: Size,
        surface: Surface,
    ): VirtualDisplay =
        projection.createVirtualDisplay(
            "Taku Live",
            size.width,
            size.height,
            size.density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null,
        ) ?: throw Unfilmed("系统不允许录屏")

    private fun pictureFormat(size: Size) =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, PICTURE_BITS)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAMES)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FRAMES.toFloat())
            // A still screen sends nothing. Players and editors expect something now and then.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, MILLISECONDS.toMicros(100))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }

    private fun soundFormat() =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SoundMixer.RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, SOUND_BITS)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SOUND_BLOCK * 2)
        }

    private inner class Encoder(
        private val track: Track,
        format: MediaFormat,
        private val writer: Mp4Writer<MediaFormat>,
    ) {
        val codec: MediaCodec = MediaCodec.createEncoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
        private val info = MediaCodec.BufferInfo()
        var ended = false
            private set

        init {
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (refused: Exception) {
                codec.release()
                throw refused
            }
        }

        /** Takes what is ready, and waits at most [micros] for the first. */
        fun drain(micros: Long) {
            var patience = micros
            while (!ended) {
                val index = codec.dequeueOutputBuffer(info, patience)
                patience = 0
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> writer.format(track, codec.outputFormat)
                    index < 0 -> return
                    else -> {
                        val described = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (info.size > 0 && !described) {
                            val data = checkNotNull(codec.getOutputBuffer(index))
                            data.position(info.offset).limit(info.offset + info.size)
                            // The sound counts from the start already. The picture has the clock of the display.
                            val at = if (track == Track.PICTURE) info.presentationTimeUs - NANOSECONDS.toMicros(startedAt) else info.presentationTimeUs
                            writer.sample(track, data, at, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                    }
                }
            }
        }

        /** Encodes what was heard until [nanos]. */
        fun speak(
            mixer: SoundMixer,
            nanos: Long,
        ) {
            var misses = 0
            while (mixer.samplesAt(nanos) - mixer.position >= SOUND_BLOCK) {
                val index = codec.dequeueInputBuffer(WAIT_MICROS)
                if (index < 0) {
                    drain(0)
                    if (++misses > MOST_MISSES) return
                    continue
                }
                val at = soundMicros(mixer.position)
                val input: ByteBuffer = checkNotNull(codec.getInputBuffer(index)).order(ByteOrder.nativeOrder())
                input.clear()
                input.asShortBuffer().put(mixer.read(SOUND_BLOCK))
                codec.queueInputBuffer(index, 0, SOUND_BLOCK * 2, at, 0)
                drain(0)
            }
        }

        fun finish(position: Long) {
            val index = codec.dequeueInputBuffer(FINISH_INPUT_MICROS)
            if (index >= 0) codec.queueInputBuffer(index, 0, 0, soundMicros(position), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }

        private fun soundMicros(position: Long) = position * 1_000_000 / SoundMixer.RATE

        fun release() = codec.release()
    }

    private class Mp4Container(
        target: FileDescriptor,
    ) : Container<MediaFormat> {
        private val muxer = MediaMuxer(target, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val info = MediaCodec.BufferInfo()

        override fun add(format: MediaFormat) = muxer.addTrack(format)

        override fun start() = muxer.start()

        override fun write(
            track: Int,
            data: ByteBuffer,
            size: Int,
            micros: Long,
            key: Boolean,
        ) {
            info.set(data.position(), size, micros, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(track, data, info)
        }

        override fun end(
            track: Int,
            micros: Long,
        ) {
            info.set(0, 0, micros, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            muxer.writeSampleData(track, ByteBuffer.allocate(0), info)
        }

        override fun stop() = muxer.stop()

        override fun release() = muxer.release()
    }

    companion object {
        private val cleaned = AtomicBoolean()

        /**
         * Returns at once. The app must already run a foreground service of the type mediaProjection. [onState] is called on
         * the recording thread.
         */
        @RequiresApi(30)
        fun start(
            context: Context,
            sound: SoundTap?,
            consent: Intent,
            onState: (RecordingState) -> Unit,
        ): SessionRecorder =
            SessionRecorder(context.applicationContext, sound, consent, onState).also { Thread({ it.run() }, "taku-live-recorder").start() }

        private const val SHORT_EDGE = 1080
        private const val FRAMES = 60
        private const val PICTURE_BITS = 12_000_000
        private const val SOUND_BITS = 128_000

        /** One AAC frame. */
        private const val SOUND_BLOCK = 1_024
        private const val WAIT_MICROS = 10_000L
        private const val MOST_MISSES = 5
        private const val FINISH_INPUT_MICROS = 200_000L
        private const val CHECK_NANOS = 2_000_000_000L
        private const val FINISH_NANOS = 3_000_000_000L
        private const val LEAST_FREE_TO_START = 500_000_000L
        private const val LEAST_FREE = 200_000_000L

        /** The file format counts in 32 bits. This is more than half an hour. */
        private const val MOST_BYTES = 3_500_000_000L
    }
}
