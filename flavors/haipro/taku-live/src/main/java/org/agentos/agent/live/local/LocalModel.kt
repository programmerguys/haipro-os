package org.agentos.agent.live.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import java.io.IOException

/** The server's chat interface. Everything blocks, and fails with an [IOException] when the server cannot be reached. */
internal class LocalModel(
    base: String,
) {
    /** The server understood the request and refuses it. */
    class Refused(
        val code: Int,
        override val message: String,
    ) : Exception()

    class Answer(
        val text: String,
        /** As the server counted the tokens. */
        val usage: JsonObject?,
    )

    private val endpoint = LocalEndpoint.client(base)

    private fun request(path: String) = Request.Builder().url(endpoint.second.newBuilder().addPathSegments(path).build())

    /** The models that are loaded. */
    fun models(): List<String> =
        endpoint.first.newCall(request("models").build()).execute().use { response ->
            val list = parse(response.checked().body?.string().orEmpty()) as? JsonObject ?: throw IOException("no list of models")
            (list["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("id") }
        }

    /** To be used once, with [read]. Cancelling it ends [read]. */
    fun ask(question: JsonObject): Call = endpoint.first.newCall(request("chat/completions").post(question.toString().toRequestBody(JSON)).build())

    /** Reads the answer as it is written. [begun] is called with the first word. */
    fun read(
        call: Call,
        begun: () -> Unit,
    ): Answer =
        call.execute().use { response ->
            val source = checkNotNull(response.checked().body).source()
            val text = StringBuilder()
            var usage: JsonObject? = null
            while (true) {
                val data = (source.readUtf8Line() ?: break).substringAfter("data:", "").trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") return Answer(text.toString(), usage)
                val part = parse(data) as? JsonObject ?: throw IOException("unreadable answer")
                part.obj("error")?.let { throw Refused(response.code, it.str("message").orEmpty()) }
                part.obj("usage")?.let { usage = it }
                val piece = ((part["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.obj("delta")?.str("content").orEmpty()
                if (piece.isEmpty()) continue
                if (text.isEmpty()) begun()
                text.append(piece)
            }
            throw IOException("the answer broke off")
        }

    private fun Response.checked(): Response {
        if (isSuccessful) return this
        val said = (parse(body?.string().orEmpty()) as? JsonObject)?.obj("error")?.str("message").orEmpty()
        // It is loading the model, or something in between cannot reach it.
        if (code >= 500 && code != 500) throw IOException("HTTP $code $said")
        throw Refused(code, said)
    }

    private fun parse(text: String): JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrNull()

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
