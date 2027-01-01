package org.agentos.agent.live.log

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What made the model answer. */
enum class Trigger {
    VOICE,
    TEXT,

    /** The phone did what the model asked for, and shows it the result. */
    TOOL_RESULT,
    BACKGROUND_AGENT,

    /** A noise had stopped the model. Nobody spoke, so it goes on. */
    RESUMED,
}

enum class Trouble {
    /** The service reported an error. */
    SERVICE,

    /** The connection ended, and not because the phone closed it. */
    CONNECTION,

    /** A question without a complete answer. */
    ANSWER,
}

/** [arguments] as the model wrote them, which is not always JSON. */
class ToolCall(
    val name: String,
    val arguments: String,
)

class Refusal(
    val tool: String,
    val reason: String,
)

class Answer(
    val status: String,
    val calls: List<ToolCall> = emptyList(),
    /** Plain text outside of a tool call, which the prompts forbid. */
    val words: String = "",
    val usage: Usage? = null,
    /** The IDs under which the agent will report what it did. */
    val commands: Collection<String> = emptyList(),
    val refused: List<Refusal> = emptyList(),
    /** Malformed arguments that the phone understood anyway. */
    val repairs: List<String> = emptyList(),
)

/** What a question showed the model. Counts only: what stands on the user's screen is not for the log. */
class Sight(
    /** `full`, `small`, or `none` when the model still has one just like it. */
    val picture: String,
    /** In the list that came with it, null without a list. */
    val controls: Int? = null,
    /** Differences to the screen before the last action, null when nobody compared. */
    val changes: Int? = null,
)

/**
 * One session as JSON objects: `session_start`, a `turn_record` for each answer of the model, an `error` for each problem
 * and `session_summary`. The backend opens a [Turn] when it asks its model and tells what came back. The agent tells what
 * became of the commands. Null means that nobody measured it, which is not the same as 0.
 *
 * Thread-safe. [write] and [spend] are called with the lock held and must not block.
 */
class SessionLog(
    private val sessionId: String,
    private val backend: String,
    private val model: String,
    private val effort: String?,
    private val speech: Speech?,
    private val rates: Rates?,
    private val write: (JsonObject) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** What an answer cost, at once. An answer without a count, as after a cancellation, is taken to cost what the last one did. */
    private val spend: (Long) -> Unit = {},
) {
    /** Who reads the replies aloud. */
    class Speech(
        val engine: String,
        val voice: String,
        val speed: Float,
    )

    internal class Outcome(
        val action: String,
        val status: String,
        val reason: String?,
        val millis: Long?,
    )

    inner class Turn internal constructor(
        private val number: Int,
        private val trigger: Trigger?,
        /** When the user's last word, the typed text or the result was there. */
        private val since: Long?,
        private var userText: String?,
        private val phoneText: String?,
        private val capture: Capture?,
        /** False for a model that watches a stream and answers whenever it likes. */
        private val asked: Boolean,
        private val contextFrames: Int?,
        private val contextItems: Int?,
        private val sight: Sight?,
    ) {
        private val askedAt = now()
        private var firstTokenAt: Long? = null
        private var answeredAt: Long? = null
        private var answer: Answer? = null
        private var interruptedBy: String? = null
        private var transcribed = trigger != Trigger.VOICE
        private val outcomes = mutableListOf<Outcome>()
        private var executedAt: Long? = null

        internal val commands = mutableSetOf<String>()
        internal var spokeAt: Long? = null
        internal var audibleAt: Long? = null
        internal var voice: String? = null

        /** Something was typed into a password field. */
        internal var secret = false

        internal val awaitsSound get() = spokeAt != null && audibleAt == null

        /** The answer has been carried out. Only a transcript or the first sound can still be missing. */
        internal val settled get() = answer != null && commands.isEmpty()
        internal val complete get() = settled && !awaitsSound && transcribed

        /** What the service understood, empty when there were no words. */
        fun heard(text: String) =
            synchronized(this@SessionLog) {
                userText = listOfNotNull(userText, text).filter { it.isNotEmpty() }.joinToString("\n")
                transcribed = true
                flush()
            }

        fun firstToken() =
            synchronized(this@SessionLog) {
                if (firstTokenAt == null) firstTokenAt = now()
            }

        /** Call this before the agent can see [Answer.commands]. */
        fun answered(answer: Answer) =
            synchronized(this@SessionLog) {
                if (this.answer != null) return@synchronized
                this.answer = answer
                answeredAt = now()
                answer.usage?.let { lastUsage = it }
                rates?.let { spend(it.cost(lastUsage)) }
                commands += answer.commands
                answer.commands.forEach { owners[it] = this }
                answer.refused.forEach { outcomes += Outcome(it.tool, "refused", it.reason, null) }
                flush()
            }

        fun interrupted(by: String) =
            synchronized(this@SessionLog) {
                if (interruptedBy == null) interruptedBy = by
            }

        internal fun executed(
            id: String,
            outcome: Outcome,
        ) {
            if (!commands.remove(id)) return
            outcomes += outcome
            executedAt = now()
        }

        internal fun record(): JsonObject {
            val answer = answer
            if (answer == null) interrupted("session_ended")
            userText?.takeIf { it.isNotEmpty() }?.let { guarded = Sensitive.mentionedIn(it) }
            val typed = answer?.calls.orEmpty().filter { it.name in TYPING }.mapNotNull { (it.parsed() as? JsonObject)?.string("text") }
            val hidden = if (secret) typed else emptyList()

            fun String.kept(): String {
                val masked = if (guarded) Sensitive.mask(this) else this
                return hidden.fold(masked) { text, value -> text.replace(value, Sensitive.HIDDEN) }.take(LONGEST_TEXT)
            }
            val usage = answer?.usage
            val cost = usage?.let { rates?.cost(it) }
            val ended = listOfNotNull(answeredAt, executedAt, audibleAt).maxOrNull()
            val latencies =
                mapOf(
                    "ttft_ms" to firstTokenAt?.minus(askedAt),
                    "response_done_ms" to answeredAt?.minus(askedAt).takeIf { asked },
                    "action_exec_ms" to outcomes.mapNotNull { it.millis }.takeIf { it.isNotEmpty() }?.sum(),
                    "tts_first_audio_ms" to spokeAt?.let { audibleAt?.minus(it) },
                    "e2e_ms" to since?.let { ended?.minus(it) }.takeIf { interruptedBy == null },
                )
            val says = answer?.calls.orEmpty().count { it.name == SAY }
            val emptySays = answer?.refused.orEmpty().count { it.tool == SAY }
            val direct = answer?.words.orEmpty().isNotBlank()
            totals.add(answer?.status, usage, cost, latencies + ("capture_ms" to capture?.millis) + ("outline_ms" to capture?.outlineMillis))
            totals.says += says
            totals.emptySays += emptySays
            if (direct) totals.direct++
            if (interruptedBy != null) totals.interrupted++
            if (answer?.repairs.orEmpty().isNotEmpty()) totals.repaired++
            totals.commands += outcomes.count { it.status != "refused" }
            totals.failed += outcomes.count { it.status == "failed" }
            totals.refused += outcomes.count { it.status == "refused" }
            return line("turn_record", askedAt) {
                put("turn", number)
                put("status", answer?.status)

                put("input_text_tokens", usage?.textIn)
                put("input_image_tokens", usage?.imageIn)
                put("input_audio_tokens", usage?.audioIn)
                put("cached_tokens", usage?.cached)
                put("output_text_tokens", usage?.textOut)
                put("output_audio_tokens", usage?.audioOut)
                put("total_tokens", usage?.total)
                put("context_frames", contextFrames)
                put("context_items", contextItems)
                put("picture", sight?.picture)
                put("frame_generation", capture?.generation)
                put("outline_controls", sight?.controls)
                put("outline_changes", sight?.changes)
                put("turn_cost", Rates.money(cost))
                put("session_cost", Rates.money(totals.cost))
                put("currency", rates?.currency)

                put("capture_ms", capture?.millis)
                put("outline_ms", capture?.outlineMillis)
                latencies.forEach { (name, millis) -> put(name, millis) }

                put("trigger", trigger?.name?.lowercase())
                put("user_text", userText?.kept())
                put("phone_text", phoneText?.kept())
                put("tool_calls", JsonArray(answer?.calls.orEmpty().map { it.record(secret || guarded, String::kept) }))
                put("repairs", JsonArray(answer?.repairs.orEmpty().map(::JsonPrimitive)))
                put("empty_say", emptySays > 0)
                put("direct_text", direct)
                put("text", answer?.words?.takeIf { it.isNotBlank() }?.kept())
                put(
                    "results",
                    JsonArray(
                        outcomes.map {
                            buildJsonObject {
                                put("action", it.action)
                                put("status", it.status)
                                put("reason", it.reason?.kept())
                                put("ms", it.millis)
                            }
                        },
                    ),
                )
                put("tts_voice", voice)
                put("interrupted", interruptedBy != null)
                put("interrupt_reason", interruptedBy)
            }
        }
    }

    private class Totals {
        var turns = 0
        var answered = 0
        var withoutUsage = 0
        var usage = Usage.NONE
        var cost: Long? = null
        val latencies = linkedMapOf<String, MutableList<Long>>()
        var says = 0
        var emptySays = 0
        var direct = 0
        var repaired = 0
        var interrupted = 0
        var commands = 0
        var failed = 0
        var refused = 0
        var late = 0
        var takenOver = 0
        val troubles = mutableMapOf<Trouble, Int>()

        fun add(
            status: String?,
            usage: Usage?,
            cost: Long?,
            latencies: Map<String, Long?>,
        ) {
            turns++
            if (status == COMPLETED) answered++
            if (usage == null) withoutUsage++ else this.usage += usage
            if (cost != null) this.cost = (this.cost ?: 0) + cost
            for ((name, millis) in latencies) if (millis != null) this.latencies.getOrPut(name) { mutableListOf() } += millis
        }
    }

    private val startedAt = now()
    private var connectMs: Long? = null
    private var readyMs: Long? = null
    private var promptVersion: String? = null

    /** Until `session_start` is complete, which needs all three. */
    private var held: MutableList<JsonObject>? = mutableListOf()
    private var closed = false

    /** In the order of the questions. */
    private val open = ArrayDeque<Turn>()
    private val owners = mutableMapOf<String, Turn>()
    private var executing: Turn? = null
    private var executingSince = 0L
    private var numbers = 0
    private var notable = 0
    private val totals = Totals()
    private var lastUsage = Usage.NONE

    /** The user's last request was about a password or a code. */
    private var guarded = false

    internal class Capture(
        val takenAt: Long,
        val millis: Long,
        val generation: Long?,
        val outlineMillis: Long?,
    )

    /** The last pictures. */
    private val captures = ArrayDeque<Capture>()

    /** [promptVersion]: see [Sensitive.fingerprint]. */
    @Synchronized
    fun connected(
        millis: Long,
        promptVersion: String,
    ) {
        connectMs = millis
        this.promptVersion = promptVersion
    }

    /** [millis] since the user's press. */
    @Synchronized
    fun ready(millis: Long) {
        if (held == null || closed) return
        readyMs = millis
        start()
    }

    private fun start() {
        val waiting = held ?: return
        held = null
        write(
            line("session_start", startedAt) {
                put("session_id", sessionId)
                put("backend", backend)
                put("model", model)
                put("effort", effort)
                put("prompt_version", promptVersion)
                put("tts_engine", speech?.engine ?: "off")
                put("tts_voice", speech?.voice)
                put("tts_speed", speech?.speed)
                put("connect_ms", connectMs)
                put("ready_ms", readyMs)
                put("pricing", rates?.describe() ?: JsonNull)
            },
        )
        waiting.forEach(write)
    }

    private fun emit(line: JsonObject) {
        held?.add(line) ?: write(line)
    }

    /**
     * [takenAt] identifies the picture. [generation]: of the screen it shows. [outlineMillis]: until the apps had described
     * that screen, null when nobody asked them.
     */
    @Synchronized
    fun captured(
        takenAt: Long,
        millis: Long,
        generation: Long? = null,
        outlineMillis: Long? = null,
    ) {
        captures.addLast(Capture(takenAt, millis, generation, outlineMillis))
        if (captures.size > PICTURES) captures.removeFirst()
    }

    /**
     * The model is being asked. Null for whatever the backend cannot know. [pictureTakenAt]: the newest picture that goes
     * with the question. Null for a model that watches a stream and is never asked.
     */
    @Synchronized
    fun turn(
        trigger: Trigger?,
        since: Long?,
        userText: String? = null,
        phoneText: String? = null,
        pictureTakenAt: Long? = null,
        contextFrames: Int? = null,
        contextItems: Int? = null,
        sight: Sight? = null,
    ): Turn {
        val capture = if (pictureTakenAt == null) captures.lastOrNull() else captures.lastOrNull { it.takenAt == pictureTakenAt }
        val turn = Turn(++numbers, trigger, since, userText, phoneText, capture, pictureTakenAt != null, contextFrames, contextItems, sight)
        if (!closed) open.addLast(turn)
        flush()
        return turn
    }

    /** The agent begins with a command. */
    @Synchronized
    fun started(command: String) {
        executing = owners[command]
        executingSince = now()
    }

    /** [reason]: why it did not work, or what else is worth knowing about it. */
    @Synchronized
    fun executed(
        command: String,
        action: String,
        succeeded: Boolean,
        reason: String? = null,
    ) {
        val turn = owners.remove(command)
        val millis = (now() - executingSince).takeIf { executing != null && executing === turn }
        executing = null
        turn?.executed(command, Outcome(action, if (succeeded) "ok" else "failed", reason, millis)) ?: return
        flush()
    }

    /** What is being typed goes into a password field. */
    @Synchronized
    fun typedSecret() {
        executing?.secret = true
    }

    /** The command under way handed words to the speaker. */
    @Synchronized
    fun spoke() {
        executing?.let { if (it.spokeAt == null) it.spokeAt = now() }
    }

    /** An action was refused because the screen had changed since the model saw it. */
    @Synchronized
    fun late() {
        totals.late++
    }

    /** The user's hand stopped the model. */
    @Synchronized
    fun takenOver() {
        totals.takenOver++
    }

    /** Replies are read in order. */
    @Synchronized
    fun audible(voice: String) {
        val turn = open.firstOrNull { it.awaitsSound } ?: return
        turn.audibleAt = now()
        turn.voice = voice
        flush()
    }

    @Synchronized
    fun trouble(
        kind: Trouble,
        message: String,
    ) {
        if (closed) return
        totals.troubles[kind] = (totals.troubles[kind] ?: 0) + 1
        emit(
            line("error", now()) {
                put("kind", kind.name.lowercase())
                put("after_turn", numbers)
                put("message", message.take(LONGEST_TEXT))
            },
        )
    }

    /** Something rare that the service said, word for word. */
    @Synchronized
    fun service(event: JsonObject) {
        if (closed || ++notable > MOST_NOTABLE) return
        emit(
            line("service_event", now()) {
                put("after_turn", numbers)
                val raw = event.toString()
                if (raw.length <= LONGEST_TEXT) put("event", event) else put("event", raw.take(LONGEST_TEXT))
            },
        )
    }

    /** The user was asked [about] something. Null: no answer. */
    @Synchronized
    fun decided(
        yes: Boolean?,
        inAdvance: Boolean,
        about: String,
    ) {
        if (closed) return
        emit(
            line("user_decision", now()) {
                put("after_turn", numbers)
                put("answer", if (yes == null) "none" else if (yes) "yes" else "no")
                put("in_advance", inAdvance && yes == true)
                put("about", about.take(LONGEST_TEXT))
            },
        )
    }

    /** Writes the turns that nothing can change any more, in order. */
    private fun flush(all: Boolean = false) {
        while (true) {
            val first = open.firstOrNull() ?: return
            // A transcript or a first sound that does not come holds up the others only for a moment.
            if (!all && !first.complete && !(first.settled && open.size > WAITING)) return
            open.removeFirst()
            owners.values.removeAll { it === first }
            emit(first.record())
        }
    }

    /** [actions]: how often the phone was touched, typed on or sent to another app. Only the first call counts. */
    @Synchronized
    fun close(
        outcome: String,
        reason: String,
        actions: Int?,
    ) {
        if (closed) return
        flush(all = true)
        start()
        closed = true
        val answered = totals.answered
        write(
            line("session_summary", now()) {
                put("session_id", sessionId)
                put("outcome", outcome)
                put("reason", reason)
                put("duration_ms", now() - startedAt)
                put("turns", totals.turns)
                put("answers", answered)
                put("actions", actions)
                put("commands", totals.commands)
                put("failed_commands", totals.failed)
                put("refused_calls", totals.refused)
                put("late_actions", totals.late)
                put("taken_over", totals.takenOver)
                val usage = totals.usage.takeIf { totals.withoutUsage < totals.turns }
                put("input_text_tokens", usage?.textIn)
                put("input_image_tokens", usage?.imageIn)
                put("input_audio_tokens", usage?.audioIn)
                put("cached_tokens", usage?.cached)
                put("output_text_tokens", usage?.textOut)
                put("output_audio_tokens", usage?.audioOut)
                put("total_tokens", usage?.total)
                put("turns_without_usage", totals.withoutUsage)
                put("session_cost", Rates.money(totals.cost))
                put("currency", rates?.currency)
                putJsonObject("latency") {
                    for ((name, values) in totals.latencies) {
                        putJsonObject(name) {
                            put("p50", percentile(values, 50))
                            put("p95", percentile(values, 95))
                            put("count", values.size)
                        }
                    }
                }
                put("direct_text", totals.direct)
                put("direct_text_rate", rate(totals.direct, answered))
                put("say_calls", totals.says)
                put("empty_say", totals.emptySays)
                put("empty_say_rate", rate(totals.emptySays, totals.says))
                put("repaired_turns", totals.repaired)
                put("interrupted_turns", totals.interrupted)
                put("errors", totals.troubles.filterKeys { it != Trouble.CONNECTION }.values.sum())
                put("disconnects", totals.troubles[Trouble.CONNECTION] ?: 0)
            },
        )
    }

    private fun line(
        type: String,
        at: Long,
        fields: JsonObjectBuilder.() -> Unit,
    ) = buildJsonObject {
        put("type", type)
        put("at", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(at).atZone(zone)))
        fields()
    }

    private fun ToolCall.parsed(): JsonElement =
        runCatching { Json.parseToJsonElement(arguments.ifBlank { "{}" }) }.getOrNull() ?: JsonPrimitive(arguments)

    private fun ToolCall.record(
        hidesTyping: Boolean,
        kept: (String) -> String,
    ): JsonObject {
        fun clean(value: JsonElement): JsonElement =
            when (value) {
                is JsonObject -> JsonObject(value.mapValues { (_, inner) -> clean(inner) })
                is JsonArray -> JsonArray(value.map(::clean))
                is JsonPrimitive -> if (value.isString) JsonPrimitive(kept(value.content)) else value
            }
        val arguments = parsed()
        val typing = hidesTyping && name in TYPING
        return buildJsonObject {
            put("name", name)
            put(
                "arguments",
                when {
                    !typing -> clean(arguments)
                    arguments is JsonObject -> JsonObject(arguments.mapValues { (key, value) -> if (key == "text") JsonPrimitive(Sensitive.HIDDEN) else clean(value) })
                    else -> JsonPrimitive(Sensitive.HIDDEN)
                },
            )
        }
    }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

    companion object {
        const val COMPLETED = "completed"
        const val SAY = "say"

        /** Their `text` goes into a field of the app in front. */
        private val TYPING = setOf("type_text", "text")
        private const val LONGEST_TEXT = 2_000
        private const val MOST_NOTABLE = 200
        private const val PICTURES = 16
        private const val WAITING = 2

        private fun rate(
            part: Int,
            whole: Int,
        ): Double? = if (whole == 0) null else Math.round(part * 10_000.0 / whole) / 10_000.0

        /** The smallest measured value that at least [percent] percent of them do not exceed. */
        fun percentile(
            values: List<Long>,
            percent: Int,
        ): Long? = if (values.isEmpty()) null else values.sorted()[(values.size * percent + 99) / 100 - 1]
    }
}
