package io.github.colonelpanic8.freefall.skydive

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One bounded foreground instruction. Never send an ambiguous write twice.
 * A local submission and an applied rule are not proof of a rendered frame. */
internal class LiveStudioRoute(
    private val active: () -> Boolean,
    private val call: suspend (String, String?) -> JsonObject?,
) {
    enum class Receipt(val notice: String, val message: String) {
        Unavailable("请先打开并连接 Taku Live Studio。", "Open and connect Taku Live Studio first."),
        Failed("工作室拒绝了这次操作。", "The studio refused this instruction. Do not retry."),
        Unconfirmed("尚未确认画面，请查看工作室。", "Rendering was not confirmed. Check the studio and do not retry."),
        Rendered("工作室画面已更新。", "The studio confirmed that it rendered the requested change."),
    }

    private fun JsonObject.token(key: String) =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 160 }

    private fun JsonObject.ready() =
        this["ok"] == JsonPrimitive(true) && this["connected"] == JsonPrimitive(true) &&
            this["foreground"] == JsonPrimitive(true)

    suspend fun run(text: String): Receipt =
        withTimeoutOrNull(12_000L) {
            if (!active()) return@withTimeoutOrNull Receipt.Unavailable
            val initial = call("status", null)
            val session = initial?.token("sessionId")
            if (initial == null || !initial.ready() || session == null || !active()) {
                return@withTimeoutOrNull Receipt.Unavailable
            }
            val args = buildJsonObject {
                put("sessionId", session)
                put("text", text)
            }
            val accepted = call("instruction", args.toString()) ?: return@withTimeoutOrNull Receipt.Unconfirmed
            if (accepted["ok"] != JsonPrimitive(true)) return@withTimeoutOrNull Receipt.Failed
            val id = accepted.token("id") ?: return@withTimeoutOrNull Receipt.Unconfirmed
            repeat(50) {
                delay(200)
                if (!active()) return@withTimeoutOrNull Receipt.Unconfirmed
                val status = call("status", null) ?: return@withTimeoutOrNull Receipt.Unconfirmed
                if (!status.ready() || status.token("sessionId") != session) return@withTimeoutOrNull Receipt.Unconfirmed
                if (status.token("lastId") == id) {
                    when (status.token("phase")) {
                        "failed" -> return@withTimeoutOrNull Receipt.Failed
                        "rendered" -> {
                            val revision = (status["revision"] as? JsonPrimitive)?.longOrNull
                            if (revision != null && revision >= 0) return@withTimeoutOrNull Receipt.Rendered
                        }
                    }
                }
            }
            Receipt.Unconfirmed
        } ?: Receipt.Unconfirmed
}
