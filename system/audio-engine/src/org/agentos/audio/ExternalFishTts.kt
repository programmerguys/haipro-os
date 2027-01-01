// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Hosts Fish Audio `s2-pro` low-latency PCM streaming inside `org.agentos.audio` so wearable adapters
 * (e.g. Ray-Ban Meta via Visor) stream 24 kHz PCM16LE over an open `ContentProvider` pipe without ever
 * touching or storing the Fish Audio API key.
 */
internal object ExternalFishTts {
    private const val TAG = "AudioFishTts"
    private const val MAX_PENDING = 8
    private const val TTFB_TIMEOUT_MS = 8_000L
    private const val PENDING_TTL_MS = 15_000L
    private const val STREAM_URI_PREFIX = "content://org.agentos.audio.open-access/tts-stream/"
    private val JSON_MEDIA = "application/json".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val expiry = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "audio-fish-tts-expiry").apply { isDaemon = true }
    }

    private class PendingStream(
        val uid: Int,
        val call: Call,
        val response: Response,
        val body: InputStream,
        val firstChunk: ByteArray,
        val expiresAtMs: Long,
        @Volatile var opened: Boolean = false,
    )

    private val pending = LinkedHashMap<String, PendingStream>()

    fun status(): JSONObject {
        val snapshot = runCatching { EngineConfig.control(JSONObject().put("op", "read")) }.getOrNull()
        val enabled = snapshot?.optBoolean("enabled") == true
        val audioEnabled = snapshot?.optBoolean("audioEnabled") == true
        val fish = snapshot?.optJSONObject("fish")
        val configured = fish?.optBoolean("configured") == true
        val model = fish?.optString("model", FishTtsProtocol.MODEL_DEFAULT)?.ifBlank { FishTtsProtocol.MODEL_DEFAULT }
            ?: FishTtsProtocol.MODEL_DEFAULT
        val voiceId = fish?.optString("voiceId", FishTtsProtocol.VOICE_NEIGHBOUR_ID)?.ifBlank { FishTtsProtocol.VOICE_NEIGHBOUR_ID }
            ?: FishTtsProtocol.VOICE_NEIGHBOUR_ID
        val voiceLabel = fish?.optString("voiceLabel", FishTtsProtocol.voiceLabel(voiceId))
            ?: FishTtsProtocol.voiceLabel(voiceId)
        return JSONObject()
            .put("available", enabled && audioEnabled && configured)
            .put("enabled", enabled)
            .put("audioEnabled", audioEnabled)
            .put("configured", configured)
            .put("model", model)
            .put("voiceId", voiceId)
            .put("voiceLabel", voiceLabel)
    }

    fun openStream(callerUid: Int, params: JSONObject): JSONObject {
        val text = params.optString("text", "").trim()
        if (text.isEmpty() || text.length > FishTtsProtocol.MAX_TEXT_CHARS) {
            throw AudioFailure("INVALID_ARGUMENT", "text must be 1..${FishTtsProtocol.MAX_TEXT_CHARS} characters")
        }
        val snapshot = EngineConfig.control(JSONObject().put("op", "read"))
        if (!snapshot.optBoolean("enabled") || !snapshot.optBoolean("audioEnabled")) {
            throw AudioFailure("POLICY_REVOKED", "Voice features are paused")
        }
        val fish = snapshot.optJSONObject("fish")
        val model = params.optString("model", "").trim().ifEmpty {
            fish?.optString("model", FishTtsProtocol.MODEL_DEFAULT)?.ifBlank { FishTtsProtocol.MODEL_DEFAULT }
                ?: FishTtsProtocol.MODEL_DEFAULT
        }
        val savedVoice = fish?.optString("voiceId", FishTtsProtocol.VOICE_NEIGHBOUR_ID)?.ifBlank { FishTtsProtocol.VOICE_NEIGHBOUR_ID }
            ?: FishTtsProtocol.VOICE_NEIGHBOUR_ID
        val requestedVoice = params.optString("voiceId", params.optString("voice", "")).trim()
        val voiceId = FishTtsProtocol.resolveVoiceId(requestedVoice, savedVoice)

        val key = EngineConfig.control(JSONObject().put("op", "fishCredential")).getString("key")
        val bodyJson = FishTtsProtocol.buildRequestBody(text, voiceId).toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url("${FishTtsProtocol.DEFAULT_BASE_URL}/v1/tts")
            .header("Authorization", "Bearer $key")
            .header("model", model)
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .build()

        val call = http.newCall(req)
        val watchdog = expiry.schedule({ call.cancel() }, TTFB_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        var response: Response? = null
        try {
            response = call.execute()
            if (!response.isSuccessful) {
                val code = response.code
                val msg = runCatching { response.body?.string()?.take(200) }.getOrNull().orEmpty()
                throw AudioFailure("TTS_HTTP_$code", msg.ifBlank { "Fish Audio HTTP $code" })
            }
            val stream = response.body?.byteStream() ?: throw AudioFailure("TTS_EMPTY", "Fish Audio returned empty body")
            val firstBuf = ByteArray(4_096)
            var filled = 0
            while (filled < 2) {
                val n = stream.read(firstBuf, filled, firstBuf.size - filled)
                if (n < 0) break
                filled += n
            }
            if (filled < 2) throw AudioFailure("TTS_EMPTY", "Fish Audio returned empty PCM stream")
            watchdog.cancel(false)
            val firstChunk = firstBuf.copyOf(filled)
            val token = UUID.randomUUID().toString()
            val entry = PendingStream(
                uid = callerUid,
                call = call,
                response = response,
                body = stream,
                firstChunk = firstChunk,
                expiresAtMs = SystemClock.elapsedRealtime() + PENDING_TTL_MS,
            )
            synchronized(pending) {
                evictExpiredLocked()
                if (pending.size >= MAX_PENDING) {
                    val oldestKey = pending.keys.firstOrNull()
                    if (oldestKey != null) {
                        val dropped = pending.remove(oldestKey)
                        dropped?.let(::closeQuietly)
                    }
                }
                pending[token] = entry
            }
            expiry.schedule({
                val expired = synchronized(pending) {
                    val cur = pending[token]
                    if (cur === entry && !cur.opened) pending.remove(token) else null
                }
                if (expired != null) closeQuietly(expired)
            }, PENDING_TTL_MS, TimeUnit.MILLISECONDS)
            Log.i(TAG, "stream opened model=$model voice=$voiceId firstBytes=$filled")
            return JSONObject()
                .put("provider", "fish-audio")
                .put("model", model)
                .put("voiceId", voiceId)
                .put("sampleRate", FishTtsProtocol.SAMPLE_RATE)
                .put("channels", FishTtsProtocol.CHANNELS)
                .put("encoding", "pcm_16le")
                .put("streamUri", STREAM_URI_PREFIX + token)
        } catch (error: AudioFailure) {
            watchdog.cancel(false)
            runCatching { response?.close() }
            call.cancel()
            throw error
        } catch (error: Exception) {
            watchdog.cancel(false)
            runCatching { response?.close() }
            call.cancel()
            throw AudioFailure("TTS_FAILED", error.message ?: error.javaClass.simpleName)
        }
    }

    fun openPipe(token: String, callerUid: Int): ParcelFileDescriptor {
        val entry = synchronized(pending) {
            evictExpiredLocked()
            val cur = pending[token] ?: throw FileNotFoundException("TTS_STREAM_EXPIRED")
            if (cur.opened || cur.uid != callerUid) throw FileNotFoundException("TTS_STREAM_EXPIRED")
            cur.opened = true
            pending.remove(token)
            cur
        }
        val pipe = ParcelFileDescriptor.createReliablePipe()
        Thread({
            val out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            var failure: String? = null
            try {
                FishTtsProtocol.copyAlignedPcm(entry.body, entry.firstChunk) { buf, len ->
                    out.write(buf, 0, len)
                }
                out.flush()
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
                entry.call.cancel()
            } finally {
                runCatching { entry.response.close() }
                if (failure != null) {
                    runCatching { pipe[1].closeWithError(failure) }
                }
                runCatching { out.close() }
            }
        }, "audio-fish-tts-pump").apply {
            isDaemon = true
            start()
        }
        return pipe[0]
    }

    private fun evictExpiredLocked() {
        val now = SystemClock.elapsedRealtime()
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val e = it.next().value
            if (now >= e.expiresAtMs || e.opened) {
                it.remove()
                if (!e.opened) closeQuietly(e)
            }
        }
    }

    private fun closeQuietly(entry: PendingStream) {
        runCatching { entry.call.cancel() }
        runCatching { entry.response.close() }
    }
}
