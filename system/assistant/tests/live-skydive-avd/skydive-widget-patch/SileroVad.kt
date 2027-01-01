package org.agentos.agent.live.skydive

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Neural voice activity detector evaluating 32 ms frames (512 samples at 16 kHz, normalized to [-1, 1])
 * and returning the probability in [0, 1] that the frame contains genuine human speech rather than
 * ambient noise, knocks, wind, or mechanical transients.
 */
internal interface VoiceActivityDetector {
    fun probability(frame16k512: FloatArray): Float

    fun reset()

    fun close()
}

/**
 * Silero VAD v5 ONNX runtime wrapper (~2.1 MB model bundled in `assets/vad/silero_vad.onnx`).
 *
 * Official v5 contract for 16 kHz:
 * - `input`: float32 `[1, 576]` = 64 samples of tail context from the previous frame + 512 new samples
 * - `state`: float32 `[2, 1, 128]` recurrent hidden state carried across frames
 * - `sr`: int64 scalar `16000`
 * - outputs: `output` float32 `[1, 1]` probability, `stateN` float32 `[2, 1, 128]` updated state
 *
 * Single-threaded (`intraOp=1`, `interOp=1`, SEQUENTIAL) for < 1 ms latency on mobile ARM CPUs with
 * deterministic native memory cleanup on every frame.
 */
internal class SileroOnnxVad private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
) : VoiceActivityDetector {
    private val srTensor: OnnxTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(SAMPLE_RATE.toLong())), longArrayOf())
    private val context64 = FloatArray(CONTEXT_SIZE)
    private val input576 = FloatArray(CONTEXT_SIZE + FRAME_SIZE)
    private var stateFlat = FloatArray(STATE_SIZE)

    @Volatile private var closed = false

    @Synchronized
    override fun probability(frame16k512: FloatArray): Float {
        if (closed || frame16k512.size < FRAME_SIZE) return 0f
        System.arraycopy(context64, 0, input576, 0, CONTEXT_SIZE)
        System.arraycopy(frame16k512, 0, input576, CONTEXT_SIZE, FRAME_SIZE)
        System.arraycopy(frame16k512, FRAME_SIZE - CONTEXT_SIZE, context64, 0, CONTEXT_SIZE)

        var inputTensor: OnnxTensor? = null
        var stateTensor: OnnxTensor? = null
        try {
            inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input576), INPUT_SHAPE)
            stateTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(stateFlat), STATE_SHAPE)
            val inputs =
                mapOf(
                    "input" to inputTensor,
                    "state" to stateTensor,
                    "sr" to srTensor,
                )
            session.run(inputs).use { result ->
                val outVal = result[0].value
                val prob =
                    when (outVal) {
                        is Array<*> -> (outVal.firstOrNull() as? FloatArray)?.firstOrNull() ?: 0f
                        is FloatArray -> outVal.firstOrNull() ?: 0f
                        else -> 0f
                    }
                val nextState = result[1].value
                copyState(nextState)
                return prob.coerceIn(0f, 1f)
            }
        } catch (e: Exception) {
            Log.w(TAG, "silero vad inference failed: ${e.javaClass.simpleName}: ${e.message}")
            return 0f
        } finally {
            runCatching { inputTensor?.close() }
            runCatching { stateTensor?.close() }
        }
    }

    private fun copyState(raw: Any?) {
        when (raw) {
            is Array<*> -> {
                var offset = 0
                for (d0 in raw) {
                    val inner = d0 as? Array<*> ?: continue
                    for (d1 in inner) {
                        val floats = d1 as? FloatArray ?: continue
                        val len = minOf(floats.size, STATE_SIZE - offset)
                        if (len > 0) {
                            System.arraycopy(floats, 0, stateFlat, offset, len)
                            offset += len
                        }
                    }
                }
            }
            is FloatArray -> {
                val len = minOf(raw.size, STATE_SIZE)
                System.arraycopy(raw, 0, stateFlat, 0, len)
            }
        }
    }

    @Synchronized
    override fun reset() {
        context64.fill(0f)
        stateFlat.fill(0f)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { srTensor.close() }
        runCatching { session.close() }
    }

    companion object {
        private const val TAG = "TakuLive"
        private const val ASSET_PATH = "vad/silero_vad.onnx"
        const val SAMPLE_RATE = 16_000
        const val FRAME_SIZE = 512
        private const val CONTEXT_SIZE = 64
        private const val STATE_SIZE = 2 * 1 * 128
        private val INPUT_SHAPE = longArrayOf(1L, (CONTEXT_SIZE + FRAME_SIZE).toLong())
        private val STATE_SHAPE = longArrayOf(2L, 1L, 128L)

        /** Loads the bundled Silero VAD v5 ONNX model, or returns null if unavailable. */
        fun createOrNull(context: Context): VoiceActivityDetector? =
            runCatching {
                val bytes = context.applicationContext.assets.open(ASSET_PATH).use { it.readBytes() }
                val env = OrtEnvironment.getEnvironment()
                val opts =
                    OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(1)
                        setInterOpNumThreads(1)
                        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    }
                val session = env.createSession(bytes, opts)
                opts.close()
                Log.i(TAG, "silero vad v5 loaded (${bytes.size / 1024} KB)")
                SileroOnnxVad(env, session)
            }.onFailure { e ->
                Log.w(TAG, "silero vad unavailable, falling back to acoustic gate: ${e.javaClass.simpleName}: ${e.message}")
            }.getOrNull()
    }
}
