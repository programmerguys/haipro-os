package org.agentos.agent.live.qwen

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.data.LiveSettings
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.log.Trouble
import org.agentos.agent.live.skydive.MicrophoneLevel
import org.agentos.agent.live.skydive.ModelBackend
import org.agentos.agent.live.skydive.ModelLink
import org.agentos.agent.live.skydive.SkydiveAbilities
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.agentos.agent.live.skydive.SkydiveFailure
import org.agentos.agent.live.skydive.SoundTap
import org.agentos.agent.live.skydive.SpeechGate
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** Alibaba Cloud's Qwen Omni Realtime, with the user's own API key. [loadLibrary] provides the picture conversion. */
internal class QwenBackend(
    private val settings: LiveSettings,
    private val loadLibrary: () -> Unit,
) : ModelBackend {
    override val level = MicrophoneLevel()
    override val gate = SpeechGate(SpeechTurns.RATE)
    override val sound = SoundTap(SpeechTurns.RATE)

    @Volatile override var microphoneFailed = false
        private set

    override val showsPointer get() = false

    override fun link(
        listening: Boolean,
        log: SessionLog,
    ): ModelLink {
        loadLibrary()
        return QwenLink(settings, level, gate, sound, log) { microphoneFailed = it }
    }
}

/** One WebSocket session. [QwenDialog] decides what is said when, this class moves it. */
private class QwenLink(
    private val settings: LiveSettings,
    level: MicrophoneLevel,
    gate: SpeechGate,
    sound: SoundTap,
    log: SessionLog,
    onMicrophoneFailed: (Boolean) -> Unit,
) : DialogLink(level, log) {
    private val created = CompletableDeferred<Unit>()
    private val ready = CompletableDeferred<Unit>()
    private var socket: WebSocket? = null
    private lateinit var tools: QwenTools

    private val microphone =
        QwenMicrophone(
            level,
            gate,
            sound,
            object : SpeechTurns.Listener {
                override fun started() = dialog.speechStarted()

                override fun audio(pcm: ByteArray) = dialog.speech(pcm)

                override fun ended() = dialog.speechEnded()

                override fun dropped() = dialog.speechDropped()
            },
            onMicrophoneFailed,
        )

    override val heardBlocks get() = microphone.blocks

    override fun tell(event: JsonObject) {
        socket?.send(event.toString())
    }

    private val listener =
        object : WebSocketListener() {
            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                val event = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
                when (event.str("type")) {
                    "session.created" -> created.complete(Unit)
                    "session.updated" -> ready.complete(Unit)
                    else -> {
                        if (ready.isCompleted) return dialog.receive(event)
                        val error = event.obj("error") ?: return
                        Log.w(TAG, "qwen: refused ${error.str("code")} ${error.str("message")?.take(200)}")
                        log.trouble(Trouble.SERVICE, "${error.str("code")} ${error.str("message")}")
                        broken("阿里云百炼没有接受会话，请检查 API Key 和业务空间 ID，以及是否开通了 ${QwenEndpoint.MODEL}。")
                    }
                }
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(1000, null)
                if (!closed.get()) {
                    Log.w(TAG, "qwen: closed by the service, $code ${reason.take(200)}")
                    log.trouble(Trouble.CONNECTION, "closed by the service, $code $reason")
                }
                broken(
                    when {
                        // Too many tokens in one minute, over all sessions of the account.
                        "quota" in reason -> "阿里云百炼暂时限流了，请过一分钟再试。"
                        "no user input" in reason -> "五分钟没有说话，会话已自动结束。"
                        else -> "阿里云百炼已断开会话（$code）。"
                    },
                )
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                if (!closed.get()) {
                    val why = response?.code ?: t.javaClass.simpleName
                    Log.w(TAG, "qwen: connection failed, $why")
                    log.trouble(Trouble.CONNECTION, "connection failed, $why")
                }
                broken(
                    when (response?.code) {
                        null -> if (connected) "与阿里云百炼的连接断开了，请检查网络。" else "连不上阿里云百炼，请检查网络。"
                        401, 403 -> "阿里云百炼不接受这个 API Key，请在设置里重新填写。"
                        404 -> "找不到这个业务空间，请在设置里检查业务空间 ID。"
                        429 -> "阿里云百炼说请求太频繁，请稍后再试。"
                        else -> "阿里云百炼暂时不可用（HTTP ${response.code}）。"
                    },
                )
            }
        }

    override fun broken(reason: String) {
        super.broken(reason)
        val failure = SkydiveFailure(reason)
        created.completeExceptionally(failure)
        ready.completeExceptionally(failure)
    }

    override suspend fun connect(
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ) {
        val started = SystemClock.elapsedRealtime()
        tools = QwenTools(display)
        dialog = QwenDialog(tools, wire, log = log)
        val key = withContext(Dispatchers.IO) { settings.qwenKey() } ?: throw SkydiveFailure("没有可用的百炼 API Key，请在设置里填写。")
        val request =
            Request
                .Builder()
                .url(QwenEndpoint.url(settings.current.qwenWorkspace))
                .header("Authorization", "Bearer $key")
                .build()
        val open = http.newWebSocket(request, listener)
        socket = open
        val linked =
            withTimeoutOrNull(CONNECT_WITHIN_MS) {
                created.await()
                val answered = SystemClock.elapsedRealtime()
                open.send(session(abilities).toString())
                ready.await()
                answered
            } ?: throw SkydiveFailure("连接阿里云百炼超时，请检查网络。")
        connected = true
        val done = SystemClock.elapsedRealtime()
        Log.i(TAG, "connected in ${done - started} ms: socket ${linked - started}, session ${done - linked}")
        log.connected(done - started, QwenPrompt.version(abilities.speech))
        if (goal.isNotBlank()) dialog.typed(goal, byUser = true)
    }

    private fun session(abilities: SkydiveAbilities) =
        buildJsonObject {
            put("type", "session.update")
            putJsonObject("session") {
                // The phone reads the words aloud itself: half a second faster than sound from the service, and cheaper.
                putJsonArray("modalities") { add("text") }
                put("instructions", QwenPrompt.instructions(ZonedDateTime.now(), abilities.speech))
                // See SpeechTurns.
                put("turn_detection", JsonNull)
                put("tools", QwenTools.DEFINITIONS)
            }
        }

    /** The model counts from 0 to 1000 on both axes, whatever the size. */
    override fun turned(display: SkydiveDisplay): String? {
        tools.display = display
        return null
    }

    override fun listen(enabled: Boolean) = microphone.set(enabled && !closed.get())

    override fun picture(
        image: Bitmap,
        closeUp: Boolean,
        outline: ScreenOutline?,
    ): Pair<ByteArray, ByteArray?> {
        fun jpeg(size: Pair<Int, Int>) = image.jpeg(size, QUALITIES, MOST_BYTES)
        val small = if (!closeUp && outline?.complete == true) jpeg(ScreenPicture.size(image.width, image.height, ScreenPicture.SMALL_TOKENS)) else null
        return jpeg(if (closeUp) image.width to image.height else ScreenPicture.size(image.width, image.height)) to small
    }

    /** A voice, to the ear of [SpeechTurns]. It cost two answers at the start of every session. */
    override fun hold() = microphone.hold()

    override fun shut() {
        microphone.set(false)
        socket?.run { if (!close(1000, null)) cancel() }
    }

    private companion object {
        const val CONNECT_WITHIN_MS = 15_000L

        /** The service takes 256 KB after Base64. */
        const val MOST_BYTES = 190_000
        val QUALITIES = listOf(82, 65, 45, 25)

        val http by lazy {
            OkHttpClient
                .Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
        }
    }
}
