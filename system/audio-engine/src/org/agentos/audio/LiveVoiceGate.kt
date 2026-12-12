// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Local voice activity and echo gating for one Live Talk capture, kept free of Android types for host tests.
 *
 * On the phone speaker the model hears its own voice: hardware AEC leaves a residual that is loud enough for the
 * provider's voice activity detection (and an energy detector) to call it user speech, so a reply interrupts itself
 * tens of milliseconds after it starts and the model answers "I'm listening" to its own echo. While a reply is
 * audible (and for [TAIL_MS] after, the speaker's acoustic tail) the uplink therefore carries silence instead of the
 * microphone, and only speech clearly above the measured echo — [BARGE_ECHO_RATIO] × its running level, at least
 * [BARGE_MIN_RMS], sustained for [BARGE_FRAMES] — counts as the owner barging in. Then the microphone (with the
 * [PREROLL_BLOCKS] it held back) goes up again and playback stops at once.
 *
 * Outside playback every block is uploaded and the provider decides turns; the local detector only drives captions
 * state ([Result.speechStarted] / [Result.speechQuiet]).
 */
internal class LiveVoiceGate {
    data class Result(val uploadMic: Boolean, val speechStarted: Boolean, val speechQuiet: Boolean)

    var noiseRms = 100.0
        private set
    /** Running level of what the microphone hears while the model speaks (echo residual after AEC). */
    var echoRms = 0.0
        private set
    var echoPeakRms = 0.0
        private set
    private var voicedFrames = 0
    private var quietFrames = 0
    private var bargeFrames = 0
    private var playingFrames = 0

    fun reset() {
        voicedFrames = 0; quietFrames = 0; bargeFrames = 0; playingFrames = 0
        noiseRms = 100.0; echoRms = 0.0; echoPeakRms = 0.0
    }

    /** Clears per-turn counters (keeps the learned noise floor), e.g. after the provider reported an interruption. */
    fun resetVoice() { voicedFrames = 0; quietFrames = 0; bargeFrames = 0 }

    /**
     * One captured block of [frames] 16 kHz samples. [speaking]: local speech is already active. [playing]: model
     * audio is audible or within its tail.
     */
    fun process(rms: Double, crossingRate: Double, frames: Int, speaking: Boolean, playing: Boolean): Result {
        val voiced = crossingRate in 0.015..0.40
        if(playing && !speaking) {
            voicedFrames = 0
            val warm = playingFrames >= WARMUP_FRAMES
            val threshold = maxOf(BARGE_MIN_RMS, echoRms * BARGE_ECHO_RATIO, noiseRms * 3.5)
            val candidate = warm && voiced && rms > threshold
            if(candidate) bargeFrames += frames else bargeFrames = 0
            // The echo estimate holds still while a barge-in builds, so the owner's own voice cannot outrun it.
            if(!candidate) echoRms = if(playingFrames == 0) rms else echoRms * (1 - ECHO_SMOOTHING) + rms * ECHO_SMOOTHING
            if(rms > echoPeakRms) echoPeakRms = rms
            playingFrames += frames
            if(bargeFrames >= BARGE_FRAMES) {
                bargeFrames = 0; quietFrames = 0
                return Result(uploadMic = true, speechStarted = true, speechQuiet = false)
            }
            return Result(uploadMic = false, speechStarted = false, speechQuiet = false)
        }
        if(!playing) playingFrames = 0
        bargeFrames = 0
        val voice = voiced && rms > maxOf(450.0, noiseRms * 3.5)
        if(voice) { voicedFrames += frames; quietFrames = 0 }
        else {
            voicedFrames = 0; quietFrames += frames
            if(!speaking && !playing) noiseRms = noiseRms * 0.98 + minOf(rms, 1000.0) * 0.02
        }
        return Result(uploadMic = true, speechStarted = !speaking && voicedFrames >= 1920, speechQuiet = speaking && quietFrames >= 9600)
    }

    /** Echo statistics for the reply that just ended, then a fresh measurement for the next one. */
    fun takeEcho(): Pair<Double, Double> = (echoRms to echoPeakRms).also { echoRms = 0.0; echoPeakRms = 0.0; playingFrames = 0 }

    companion object {
        /** Speaker tail after the last written frame has played (output latency plus room decay). */
        const val TAIL_MS = 350L
        const val BARGE_MIN_RMS = 900.0
        const val BARGE_ECHO_RATIO = 3.0
        /** 280 ms of sustained loud, voiced input: syllables of echo are shorter than that. */
        const val BARGE_FRAMES = 4480
        /** The first 200 ms of a reply only measure the echo. */
        const val WARMUP_FRAMES = 3200
        const val ECHO_SMOOTHING = 0.05
        /** 8 × 40 ms of held-back microphone audio sent ahead of a barge-in, so its first syllable is not lost. */
        const val PREROLL_BLOCKS = 8
    }
}
