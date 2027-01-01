package org.agentos.agent.live.qwen

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import org.agentos.agent.live.skydive.MicrophoneLevel
import org.agentos.agent.live.skydive.SoundTap
import org.agentos.agent.live.skydive.SpeechGate
import java.nio.ByteBuffer

/** Records while it is on and passes complete sentences to [listener]. Off means that the microphone is closed. */
internal class QwenMicrophone(
    private val level: MicrophoneLevel,
    private val gate: SpeechGate,
    private val sound: SoundTap,
    private val listener: SpeechTurns.Listener,
    private val onFailed: (Boolean) -> Unit,
) {
    private class Recording(
        val run: (Recording) -> Unit,
    ) : Thread("taku-live-microphone") {
        @Volatile var on = true

        override fun run() = run(this)
    }

    private var recording: Recording? = null

    @Volatile var blocks = 0L
        private set

    @Volatile private var held = false

    /** See [SpeechTurns.hold]. */
    fun hold() {
        held = true
    }

    @Synchronized
    fun set(on: Boolean) {
        if (on == (recording != null)) return
        recording?.on = false
        recording = if (on) Recording(::record).also(Thread::start) else null
    }

    /** The session asked for the permission before it turned this on. */
    @SuppressLint("MissingPermission")
    private fun record(recording: Recording) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val turns = SpeechTurns(listener)
        var record: AudioRecord? = null
        val effects = mutableListOf<android.media.audiofx.AudioEffect>()
        try {
            val least = AudioRecord.getMinBufferSize(SpeechTurns.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            record =
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SpeechTurns.RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(least, SpeechTurns.BLOCK_BYTES * 8),
                )
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId)?.let(effects::add)
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId)?.let(effects::add)
            effects.forEach { it.enabled = true }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            level.reset()
            onFailed(false)
            while (recording.on) {
                val pcm = ByteArray(SpeechTurns.BLOCK_BYTES)
                var filled = 0
                while (filled < pcm.size) {
                    val count = record.read(pcm, filled, pcm.size - filled)
                    check(count > 0)
                    filled += count
                }
                if (!recording.on) break
                val buffer = ByteBuffer.wrap(pcm)
                level.observePcm16(buffer, pcm.size)
                sound.pass(buffer, pcm.size)
                gate.filter(buffer, pcm.size)
                blocks++
                if (held) {
                    held = false
                    turns.hold()
                }
                // The phone itself is talking. What it hears now is not a request.
                if (gate.speaking) turns.reset() else turns.feed(pcm)
            }
        } catch (_: RuntimeException) {
            // Refused, taken by a call, or not ours to open.
            if (recording.on) onFailed(true)
        } finally {
            turns.reset()
            level.reset()
            effects.forEach { it.release() }
            record?.release()
        }
    }
}
