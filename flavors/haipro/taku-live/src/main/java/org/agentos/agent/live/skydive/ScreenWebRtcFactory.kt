package org.agentos.agent.live.skydive

import android.content.Context
import android.media.AudioFormat
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenEncoderFactory
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.locks.LockSupport

/** Lazily owns native WebRTC PeerConnectionFactories for screen-only and listening sessions. */
class ScreenWebRtcFactory(
    context: Context,
) {
    private val appContext = context.applicationContext

    private val initialized by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions
                .builder(appContext)
                .createInitializationOptions(),
        )
    }

    /** Only the native library, for a session that needs no more of it than the picture conversion. */
    internal fun load() = initialized

    /** Loads the native library and starts its threads, which a session otherwise waits for. Records nothing. */
    internal fun warm(listening: Boolean) {
        if (listening) listeningScreenFactory else screenFactory
    }

    internal val screenLevel = MicrophoneLevel()
    internal val speechGate = SpeechGate()
    internal val screenSound = SoundTap(48_000)

    @Volatile internal var screenMicrophoneFailed = false
        private set

    internal val screenFactory: PeerConnectionFactory by lazy {
        initialized
        var nextBuffer = 0L
        val silence =
            JavaAudioDeviceModule
                .builder(appContext)
                .setSampleRate(48_000)
                .setAudioBufferCallback { _, _, _, _, _, _ ->
                    val now = System.nanoTime()
                    nextBuffer = maxOf(now, nextBuffer + 10_000_000L)
                    LockSupport.parkNanos(nextBuffer - now)
                    nextBuffer
                }.createAudioDeviceModule()
        silence.setAudioRecordEnabled(false)
        silence.setMicrophoneMute(true)
        silence.setSpeakerMute(true)
        try {
            PeerConnectionFactory
                .builder()
                .setAudioDeviceModule(silence)
                .setVideoEncoderFactory(ScreenEncoderFactory())
                .createPeerConnectionFactory()
        } finally {
            silence.release()
        }
    }

    internal val listeningScreenFactory: PeerConnectionFactory by lazy {
        initialized
        val microphone =
            JavaAudioDeviceModule
                .builder(appContext)
                .setInputSampleRate(48_000)
                .setAudioBufferCallback { buffer, format, _, _, bytes, timestamp ->
                    if (format == AudioFormat.ENCODING_PCM_16BIT) {
                        screenLevel.observePcm16(buffer, bytes)
                        screenSound.pass(buffer, bytes)
                        speechGate.filter(buffer, bytes)
                    }
                    timestamp
                }.setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .setAudioRecordErrorCallback(
                    object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                        override fun onWebRtcAudioRecordInitError(message: String?) {
                            screenMicrophoneFailed = true
                        }

                        override fun onWebRtcAudioRecordStartError(
                            code: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                            message: String?,
                        ) {
                            screenMicrophoneFailed = true
                        }

                        override fun onWebRtcAudioRecordError(message: String?) {
                            screenMicrophoneFailed = true
                        }
                    },
                ).setAudioRecordStateCallback(
                    object : JavaAudioDeviceModule.AudioRecordStateCallback {
                        override fun onWebRtcAudioRecordStart() {
                            screenLevel.reset()
                            screenMicrophoneFailed = false
                        }

                        override fun onWebRtcAudioRecordStop() = screenLevel.reset()
                    },
                ).createAudioDeviceModule()
        microphone.setSpeakerMute(true)
        try {
            PeerConnectionFactory
                .builder()
                .setAudioDeviceModule(microphone)
                .setVideoEncoderFactory(ScreenEncoderFactory())
                .createPeerConnectionFactory()
        } finally {
            microphone.release()
        }
    }
}
