package org.agentos.agent.live.skydive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.agentos.agent.live.auth.SubscriptionAccess
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import java.util.concurrent.TimeUnit

/** Subscription-only SkydiveEvents/1 WebRTC signaling endpoint (`POST /realtime/sd`). */
internal class SkydiveSignaling(
    private val access: SubscriptionAccess,
    private val effort: String,
    client: OkHttpClient = shared,
    private val replies: Replies = Replies.OVERLAY,
    private val endpointUrl: String = "$HOST/realtime/sd",
    private val early: EarlyConnection = sharedEarly,
) : SkydiveSignaler {
    enum class Replies(
        val instruction: String,
    ) {
        NONE(SkydivePrompts.LIVE_SILENT),
        IN_APP(SkydivePrompts.LIVE_IN_APP),
        OVERLAY(SkydivePrompts.LIVE_OVERLAY),
    }

    private val http =
        client
            .newBuilder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .callTimeout(45, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

    override suspend fun answer(
        offer: String,
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ): String =
        withContext(Dispatchers.IO) {
            val authorized =
                try {
                    access.authorize(Request.Builder().url(endpointUrl))
                } catch (_: IllegalStateException) {
                    throw SkydiveFailure("ChatGPT 登录无法续期。请检查网络，或重新登录。")
                }
            val request =
                authorized
                    .header("User-Agent", "Skydive/1.0 (macOS) SkydiveEvents/1")
                    .header("OAI-Client-Version", "26.1213.1002518")
                    .post(payload(offer, goal, display, abilities).toString().toRequestBody("application/json".toMediaType()))
                    .build()
            early.await()
            suspendCancellableCoroutine { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(
                    runCatching {
                        call.execute().use { response ->
                            if (!response.isSuccessful) {
                                val reason =
                                    when (response.code) {
                                        401 -> "请重新登录 ChatGPT"
                                        403 -> "这个 ChatGPT 账号可能没有使用权限"
                                        429 -> "账号额度已用完，请稍后再试"
                                        else -> "服务没有接受这次会话"
                                    }
                                throw SkydiveFailure("$reason（HTTP ${response.code}）。")
                            }
                            val answer =
                                Json
                                    .parseToJsonElement(checkNotNull(response.body).string())
                                    .jsonObject
                                    .obj("transport")
                                    ?.str("sdp")
                            answer?.takeIf { it.isNotBlank() } ?: throw SkydiveFailure("服务没有返回连接信息，请重试。")
                        }
                    },
                )
            }
        }

    override fun instructions(
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ) = SkydivePrompts.context(display, replies, abilities)

    companion object {
        private const val HOST = "https://chatgpt.com"

        /**
         * Keeps the connection for the next session. A network change can kill it without a word; the pings notice
         * that, where a session would wait for its answer until the timeout.
         */
        private val shared by lazy { OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS).build() }
        private val sharedEarly by lazy { EarlyConnection(shared, "$HOST/robots.txt") }

        /** Call when a session is likely soon. The host learns that this phone is there, nothing else. */
        fun openEarly() = sharedEarly.open()
    }

    internal fun payload(
        offer: String,
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities = SkydiveAbilities(),
    ): JsonObject =
        buildJsonObject {
            putJsonObject("session") {
                put("type", "skydive")
                putJsonObject("computer") {
                    put("platform", "macos")
                    put("reasoning_effort", effort)
                    putJsonArray("command_extensions") { add(JsonPrimitive("hangup")) }
                    if (replies != Replies.NONE) {
                        putJsonObject("drawing") {
                            putJsonArray("supported") {
                                add(JsonPrimitive("ink"))
                                add(JsonPrimitive("annotations.clear"))
                            }
                        }
                    }
                    putJsonObject("timing") {
                        put("sleep_mode", "relative")
                        put("client_monotonic", true)
                        put("client_action_freshness", true)
                    }
                }
                put("context", SkydivePrompts.context(display, replies, abilities))
                if (goal.isNotBlank()) {
                    putJsonArray("input") {
                        addJsonObject {
                            put("type", "message")
                            put("role", "user")
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "input_text")
                                    put("text", goal)
                                }
                            }
                        }
                    }
                }
            }
            putJsonObject("transport") {
                put("type", "webrtc")
                put("dcid", 0)
                put("sdp", offer)
            }
        }
}
