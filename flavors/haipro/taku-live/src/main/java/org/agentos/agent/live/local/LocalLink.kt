package org.agentos.agent.live.local

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.local.LocalAction.digits
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.log.Trouble
import org.agentos.agent.live.qwen.DialogLink
import org.agentos.agent.live.qwen.QwenDialog
import org.agentos.agent.live.qwen.QwenTools
import org.agentos.agent.live.skydive.Ears
import org.agentos.agent.live.skydive.MicrophoneLevel
import org.agentos.agent.live.skydive.ModelBackend
import org.agentos.agent.live.skydive.ModelLink
import org.agentos.agent.live.skydive.SkydiveAbilities
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.agentos.agent.live.skydive.SkydiveFailure
import org.agentos.agent.live.skydive.SpeechGate
import java.io.IOException
import kotlin.math.roundToInt

/**
 * A small model on the user's own computer, see [LocalEndpoint]. It has no ears, so [ears] listens on the phone.
 * [loadLibrary] provides the picture conversion.
 */
internal class LocalBackend(
    private val url: String,
    private val ears: (Ears.Listener, speaking: () -> Boolean) -> Ears,
    private val lanAllowed: () -> Boolean = { true },
    private val loadLibrary: () -> Unit,
) : ModelBackend {
    override val level = MicrophoneLevel()
    override val gate = SpeechGate()

    @Volatile override var microphoneFailed = false
        private set

    override val showsPointer get() = false
    override val sharesVoice get() = true

    override fun link(
        listening: Boolean,
        log: SessionLog,
    ): ModelLink {
        loadLibrary()
        return LocalLink(url, level, log, { ears(it) { gate.speaking } }, lanAllowed) { microphoneFailed = it }
    }
}

/**
 * One request for each question of the [QwenDialog]. To the dialog it plays the realtime service that the dialog was
 * written for: an answer is announced, begins, and is complete or not.
 */
private class LocalLink(
    private val url: String,
    private val level: MicrophoneLevel,
    log: SessionLog,
    ears: (Ears.Listener) -> Ears,
    private val lanAllowed: () -> Boolean,
    private val onMicrophoneFailed: (Boolean) -> Unit,
) : DialogLink(level, log) {
    private class Asked(
        val question: QwenDialog.Question,
    ) {
        @Volatile var call: Call? = null

        @Volatile var cancelled = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val model = LocalModel(url)
    private lateinit var tools: QwenTools
    private lateinit var judge: LocalJudge
    private val homophones = Homophones(TakuLiveApps::syllable)
    private var question: QwenDialog.Question? = null

    /** The last request that was spoken, and whether anything came of it. */
    @Volatile private var heard = ""

    @Volatile private var answered = true

    @Volatile private var asked: Asked? = null

    @Volatile override var heardBlocks = 0L
        private set

    /** The recogniser makes no words of a vibration. */
    override fun hold() = Unit

    private val ears =
        ears(
            object : Ears.Listener {
                override fun started() = dialog.speechStarted()

                override fun said(
                    text: String,
                    silentFor: Long,
                ) = request(text, silentFor)

                override fun dropped() = dialog.said("", 0)

                override fun failed(broken: Boolean) = onMicrophoneFailed(broken)

                override fun level(loudness: Float) {
                    heardBlocks++
                    level.observe(loudness)
                }
            },
        )

    private fun request(
        text: String,
        silentFor: Long,
    ) {
        // Whoever pauses in the middle of a sentence has interrupted what it began with.
        val whole = if (!answered && GOES_ON.containsMatchIn(text)) "$heard，$text" else text
        heard = whole.digits()
        answered = false
        dialog.said(heard, silentFor)
    }

    override suspend fun connect(
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ) {
        val started = SystemClock.elapsedRealtime()
        tools = QwenTools(display)
        judge = LocalJudge(tools, TakuLiveApps::isName) { words, names -> homophones.mend(words, names + TakuLiveApps.names()) }
        dialog = QwenDialog(tools, wire, log = log, service = SERVICE)
        val models =
            withContext(Dispatchers.IO) {
                try {
                    model.models()
                } catch (unreachable: IOException) {
                    val blocked = if (lanAllowed()) "" else ", no local network permission"
                    log.trouble(Trouble.CONNECTION, "connection failed, ${unreachable.javaClass.simpleName}$blocked")
                    throw SkydiveFailure(unreachable())
                } catch (refused: LocalModel.Refused) {
                    throw SkydiveFailure("$url 不是可用的模型服务（HTTP ${refused.code}）。")
                }
            }
        if (LocalEndpoint.MODEL !in models) throw SkydiveFailure("$url 上没有模型 ${LocalEndpoint.MODEL}。")
        connected = true
        val took = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "connected in $took ms")
        log.connected(took, LocalPrompt.version)
        if (goal.isNotBlank()) dialog.typed(goal, byUser = true)
    }

    /** The model counts from 0 to 1000 on both axes, whatever the size. */
    override fun turned(display: SkydiveDisplay): String? {
        tools.display = display
        return null
    }

    private fun unreachable() =
        if (!lanAllowed()) "系统没有允许 Taku 访问本地网络，所以连不上 $url。请打开 Taku Live 面板开始会话，在弹窗里点「允许」。"
        else "连不上局域网模型 $url。请确认电脑开着、服务在运行，手机和它在同一个网络，或在设置里改用 Tailscale 地址。"

    override fun ask(question: QwenDialog.Question) {
        this.question = question
    }

    override fun tell(event: JsonObject) {
        when (event.str("type")) {
            "response.create" -> {
                val next = Asked(checkNotNull(question))
                asked = next
                scope.launch { answer(next) }
            }
            "response.cancel" -> {
                val last = asked ?: return
                last.cancelled = true
                // Closes a socket, which the main thread may not.
                scope.launch { last.call?.cancel() }
            }
        }
    }

    private suspend fun answer(asked: Asked) {
        tellDialog("response.created") {}
        val usage = mutableListOf<JsonObject>()
        while (true) {
            val question = judge.part(asked.question, spoken = heard.isNotEmpty() && heard in asked.question.request)
            val answer =
                judge.shortcut(question)?.also { delay(NOTED_MS) } ?: run {
                    val written = write(LocalPrompt.request(question), asked) ?: return
                    written.usage?.let(usage::add)
                    // Half an answer is refused by the dialog, which tells the model.
                    val action = LocalAction.read(written.text, question.picture.outline) ?: return call(written.text, usage)
                    judge.check(action, question)
                }
            if (asked.cancelled) {
                nothing("cancelled")
                return
            }
            if (judge.goesOn(answer, asked.question)) continue
            judge.remember(answer, question.picture.outline)
            return call(answer.toString(), usage)
        }
    }

    /** Null when nobody wants the answer any more, or there is none. The dialog knows then. */
    private suspend fun write(
        request: JsonObject,
        asked: Asked,
    ): LocalModel.Answer? {
        var attempt = 0
        while (true) {
            val call = model.ask(request)
            asked.call = call
            if (asked.cancelled) return nothing("cancelled")
            try {
                return model.read(call) { tellDialog("response.text.delta") {} }
            } catch (broken: IOException) {
                if (asked.cancelled) return nothing("cancelled")
                Log.w(TAG, "local model: ${broken.javaClass.simpleName}, attempt ${attempt + 1}")
                log.trouble(Trouble.CONNECTION, "connection failed, ${broken.javaClass.simpleName}")
                if (++attempt >= ATTEMPTS) {
                    broken(unreachable())
                    return null
                }
                delay(RETRY_MS * attempt)
            } catch (refused: LocalModel.Refused) {
                return nothing("failed", "HTTP ${refused.code} ${refused.message}")
            }
        }
    }

    private fun nothing(
        status: String,
        error: String? = null,
    ): LocalModel.Answer? {
        done(status, error = error)
        return null
    }

    private fun call(
        arguments: String,
        usage: List<JsonObject>,
    ) {
        answered = true
        tellDialog("response.function_call_arguments.done") {
            put("call_id", "call")
            put("name", "phone")
            put("arguments", arguments)
        }
        done(SessionLog.COMPLETED, usage)
    }

    /** [usage]: of each request that it took. */
    private fun done(
        status: String,
        usage: List<JsonObject>? = null,
        error: String? = null,
    ) = tellDialog("response.done") {
        putJsonObject("response") {
            put("status", status)
            usage?.let {
                fun sum(key: String) = it.sumOf { one -> (one[key] as? JsonPrimitive)?.longOrNull ?: 0 }
                putJsonObject("usage") {
                    put("input_tokens", sum("prompt_tokens"))
                    put("output_tokens", sum("completion_tokens"))
                    put("total_tokens", sum("total_tokens"))
                    putJsonObject("input_tokens_details") {
                        put("cached_tokens", it.sumOf { one -> (one.obj("prompt_tokens_details")?.get("cached_tokens") as? JsonPrimitive)?.longOrNull ?: 0 })
                    }
                }
            }
            error?.let { putJsonObject("status_details") { putJsonObject("error") { put("message", it) } } }
        }
    }

    private fun tellDialog(
        type: String,
        fields: JsonObjectBuilder.() -> Unit,
    ) {
        if (closed.get()) return
        dialog.receive(
            buildJsonObject {
                put("type", type)
                fields()
            },
        )
    }

    override fun listen(enabled: Boolean) {
        if (!enabled) level.reset()
        ears.listen(enabled && connected)
    }

    override suspend fun beforeSpeech() = ears.rest()

    override fun picture(
        image: Bitmap,
        closeUp: Boolean,
        outline: ScreenOutline?,
    ): Pair<ByteArray, ByteArray?> {
        val scale = minOf(1.0, LONG_SIDE / maxOf(image.width, image.height))
        return image.jpeg((image.width * scale).roundToInt() to (image.height * scale).roundToInt(), listOf(QUALITY)) to null
    }

    override fun shut() {
        ears.close()
        val last = asked
        last?.cancelled = true
        scope.launch {
            last?.call?.cancel()
            scope.cancel()
        }
    }

    private companion object {
        val GOES_ON = Regex("^(然后|接着|再|之后)")
        val SERVICE = QwenDialog.Service("局域网模型", remembers = false, longestLoop = 15)

        /** What the user's own tests found best: 481 by 1080 on a Pixel 9. */
        const val LONG_SIDE = 1080.0
        const val QUALITY = 85

        /** The session notes that a picture was sent just after it handed it over. No model answers that fast. */
        const val NOTED_MS = 60L

        /** The phone changes from one access point to the next, or the server starts again. */
        const val ATTEMPTS = 3
        const val RETRY_MS = 700L
    }
}
