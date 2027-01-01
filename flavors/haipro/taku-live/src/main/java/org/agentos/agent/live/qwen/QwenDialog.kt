package org.agentos.agent.live.qwen

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.log.Answer
import org.agentos.agent.live.log.Refusal
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.log.Sight
import org.agentos.agent.live.log.ToolCall
import org.agentos.agent.live.log.Trigger
import org.agentos.agent.live.log.Trouble
import java.util.Base64

/**
 * Turns what the user says, what the screen shows and what the phone did into one orderly conversation with Qwen
 * Realtime. The service answers only when asked, so this class decides when: after a sentence, after a typed message, and
 * after each action once the screen has settled.
 *
 * What the service does, as measured: pictures count only together with some sound, so a step without speech carries a
 * moment of silence. There is one answer at a time. An answer cannot be cancelled before it has been announced. A
 * cancelled one leaves half-written calls behind, so calls are only believed once their answer is complete.
 *
 * Results go back as a sentence, not as `function_call_output`. Sent before the next turn, each of those blocks one of
 * eight places for good, and the ninth action ends the conversation. Sent inside the next turn, the model answers the
 * request before the last one.
 *
 * With every answer the service bills all that the conversation holds again, and it has no lower price for what it has
 * seen before. So only the last [KEPT] turns stay in it, and [QwenMemory] tells the rest in words. Each question is handed
 * in as one piece: the service joins two pieces of sound in a row, and then confirms that it deleted the second one but
 * goes on billing it.
 *
 * What the apps say about their screen comes along as a list of controls, always only the newest: it stands in the record,
 * which is replaced with every question. After an action the model also reads what that changed.
 *
 * All of this is for a service that holds the conversation. One that does not gets each question as a whole, see [Service]
 * and [Wire.question]. Everything else here, from waiting for a still screen to making way for the user, is the same.
 *
 * Thread-safe. [Wire] is called with the lock held and must not block.
 */
internal class QwenDialog(
    private val tools: QwenTools,
    private val wire: Wire,
    private val now: () -> Long = System::currentTimeMillis,
    /** Shares [now]'s clock. */
    private val log: SessionLog? = null,
    private val service: Service = Service.MODEL_STUDIO,
) {
    /** Who answers. */
    class Service(
        /** As the user reads it. */
        val name: String,
        /** It holds the conversation. */
        val remembers: Boolean,
        /** Steps without a word from the user. */
        val longestLoop: Int,
    ) {
        companion object {
            val MODEL_STUDIO = Service("阿里云百炼", remembers = true, longestLoop = 30)
        }
    }

    /** All that a question consists of, for a service that does not remember the one before. */
    class Question(
        val picture: ScreenPicture,
        /** What the user wants. */
        val request: String,
        /** What has been done about it. */
        val steps: List<String>,
        /** What the user wanted before that. */
        val earlier: String?,
        /** What became of the last action, and messages that are not from the user. */
        val news: List<String>,
    )

    interface Wire {
        /** To the service. */
        fun send(event: JsonObject)

        /** Comes just before the `response.create` it belongs to, if the service does not remember. */
        fun question(question: Question) = Unit

        /** To the agent, in the Skydive vocabulary. */
        fun deliver(event: JsonObject)

        fun fail(reason: String)

        fun log(line: String)
    }

    private enum class Reply { NONE, ASKED, RUNNING }

    private class Call(
        val id: String,
        val name: String,
        val arguments: String,
    )

    /** A call whose commands the agent is executing. [name] is null for words that came without a call. */
    private class Running(
        val name: String?,
        val open: MutableSet<String>,
        val outline: String,
    ) {
        var failed = false
    }

    /** What the model is told about one call. [moves]: the screen should look different afterwards. */
    private class Result(
        val name: String,
        val problem: String? = null,
        val note: String? = null,
        val moves: Boolean = false,
        /** Null when it never began. */
        val outline: String? = null,
    )

    /** What the next question to the model waits for. */
    private class Step(
        /** The picture has to be this new. */
        val since: Long,
        /** The screen also has to have come to rest after an action. */
        val settle: Boolean,
        /** When what it is about happened. */
        val origin: Long,
        val spoken: Boolean = false,
        val results: List<Result> = emptyList(),
    )

    /** One question and its answer, as the service holds them. */
    private class Exchange(
        /** Null when the user did not speak in it. */
        val spoken: QwenMemory.Request?,
        /** Null when it would have shown nothing new. */
        val picture: ScreenPicture?,
        /** How many items it consists of, without the record. */
        var size: Int,
        /** The service has yet to name the item that holds the record. */
        var recordDue: Boolean,
    ) {
        val items = mutableListOf<String>()
        var record: String? = null
    }

    private class Text(
        val text: String,
        val because: Trigger,
    ) {
        /** Not added by the phone. */
        val byUser get() = because == Trigger.TEXT || because == Trigger.VOICE
    }

    private var reply = Reply.NONE
    private var askedAt = 0L

    /** The user has moved on from the answer under way. */
    private var overtaken = false

    /** The answer under way is one more step of a task, not the first reaction to what the user said. */
    private var goingOn = false
    private val calls = mutableListOf<Call>()
    private var words = ""

    private var running = emptyList<Running>()
    private var ends = false
    private var wait = 0L

    /** The user spoke or typed while the agent was still executing. */
    private var dropped = false
    private val notes = mutableListOf<String>()

    private var step: Step? = null
    private var settled = false

    /** Results that go out with the next question. */
    private val owed = mutableListOf<Result>()
    private var rounds = 0
    private var failures = 0
    private var marked = false

    /** The last action left the screen as it was. */
    private var unmoved = false

    /** "Done" has been sent back once for that. */
    private var doubted = false
    private var ids = 0

    private val texts = mutableListOf<Text>()
    private var textAt = 0L

    /** Why the next question is asked, unless the user speaks. */
    private var trigger = Trigger.TOOL_RESULT

    /** What the log holds about the last question. */
    private var turn: SessionLog.Turn? = null

    private val memory = QwenMemory()

    /** What the service still holds, oldest first. */
    private val exchanges = ArrayDeque<Exchange>()

    /** The one with the newest picture. The service may have forgotten it. */
    private var shown: Exchange? = null

    private var hearing = false
    private var heardAt = 0L

    /** The service holds sound that is not part of the conversation yet. */
    private var sounds = false

    private var latest: ScreenPicture? = null

    /** What the model saw for the answer under way, or one that looks just like it. */
    private var seen: ScreenPicture? = null

    /** For each turn that was handed in and not confirmed yet: what was said in it, and its place in the log. */
    private val turns = ArrayDeque<Spoken?>()

    /** Those whose words are still to come, by item ID. */
    private val unheard = mutableMapOf<String, Spoken>()

    private class Spoken(
        val request: QwenMemory.Request,
        val turn: SessionLog.Turn?,
    )

    /** Something was going on when the user seemed to speak. */
    private var interrupted = false

    /** Pictures cost time to compress. Nobody needs them while the phone only listens. */
    val wantsPicture: Boolean
        @Synchronized get() = hearing || step != null || texts.isNotEmpty() || running.isNotEmpty()

    @Synchronized
    fun picture(picture: ScreenPicture) {
        val before = latest
        latest = picture
        val step = step
        if (step != null && step.settle && picture.takenAt >= step.since) {
            settled = (before != null && before.takenAt >= step.since && before.sketch.still(picture.sketch)) ||
                picture.takenAt >= step.since + LONGEST_SETTLE_MS
        }
        proceed()
    }

    @Synchronized
    fun speechStarted() {
        interrupted = reply != Reply.NONE || running.isNotEmpty() || step != null
        hearing = true
        heardAt = now()
        moveOn("sound_heard")
    }

    @Synchronized
    fun speech(pcm: ByteArray) {
        if (hearing) sound(pcm)
    }

    @Synchronized
    fun speechEnded() {
        if (!hearing) return
        hearing = false
        askedAt = now()
        step = Step(since = heardAt, settle = false, origin = askedAt - SpeechTurns.SILENCE_MS, spoken = true)
        proceed()
    }

    /** The microphone went off in the middle of a sentence. */
    @Synchronized
    fun speechDropped() {
        if (!hearing) return
        hearing = false
        sounds = false
        send("input_audio_buffer.clear") {}
    }

    /** [byUser]: anything else, such as a background agent's answer, waits for its turn. */
    @Synchronized
    fun typed(
        text: String,
        byUser: Boolean,
    ) {
        add(text, if (byUser) Trigger.TEXT else Trigger.BACKGROUND_AGENT)
        if (byUser) moveOn("user_typed") else memory.did("收到“${text.take(LONGEST_NEWS)}”")
        proceed()
    }

    /**
     * The phone itself understood what the user said since [speechStarted], whose last word was [silentFor] ago. Without
     * words it was only a noise.
     */
    @Synchronized
    fun said(
        text: String,
        silentFor: Long,
    ) {
        hearing = false
        if (text.isNotEmpty()) {
            add(text, Trigger.VOICE)
            textAt = now() - silentFor
            moveOn("user_spoke")
        } else {
            resume()
        }
        proceed()
    }

    /** Nobody asked for anything, and what the noise interrupted goes on. */
    private fun resume() {
        wire.log("qwen: no words heard" + if (interrupted) ", going on" else "")
        // Without the words it loses count of a long task, and goes on past its end.
        if (interrupted) add("$GO_ON“${memory.words}”", Trigger.RESUMED)
    }

    private fun add(
        text: String,
        because: Trigger,
    ) {
        if (texts.isEmpty()) textAt = now()
        texts += Text(text, because)
        if (trigger != Trigger.TEXT && trigger != Trigger.VOICE) trigger = because
    }

    /** Why the action that just ran did not work, or what came of it. */
    @Synchronized
    fun note(text: String) {
        if (running.isNotEmpty()) notes += text
    }

    /**
     * The user's own finger is on the screen. Returns whether that ended something. What they have only just asked for is
     * still answered: it may need no more than words, and the agent does not touch the screen while the finger is there.
     */
    @Synchronized
    fun takenOver(): Boolean {
        val resumes = texts.removeAll { it.because == Trigger.RESUMED }
        val busy =
            resumes || step?.settle == true || (running.isNotEmpty() && !dropped && !ends) || (reply != Reply.NONE && !overtaken && goingOn)
        if (!busy) return false
        if (resumes) trigger = texts.firstOrNull()?.because ?: Trigger.TOOL_RESULT
        moveOn("user_touched")
        memory.did(BY_HAND)
        wire.log("qwen: the user took over")
        proceed()
        return true
    }

    /** The agent's `computer.command.results`. */
    @Synchronized
    fun results(event: JsonObject) {
        for (result in (event["results"] as? JsonArray).orEmpty()) {
            val id = (result as? JsonObject)?.str("command_id") ?: continue
            val owner = running.firstOrNull { it.open.remove(id) } ?: continue
            if (result.str("status") != "succeeded") owner.failed = true
        }
        if (running.isEmpty() || running.any { it.open.isNotEmpty() }) return
        val note = notes.joinToString(" ").takeIf { it.isNotEmpty() }
        finish(
            running.mapNotNull { call ->
                when {
                    call.name == null -> null
                    call.failed -> Result(call.name, problem = note ?: NOT_DONE, outline = call.outline)
                    call.name == "say" -> null
                    else -> Result(call.name, note = note, moves = call.name in MOVES, outline = call.outline)
                }
            },
        )
    }

    private fun finish(results: List<Result>) {
        val stop = ends || dropped
        running = emptyList()
        notes.clear()
        dropped = false
        if (!stop && ++rounds > service.longestLoop) {
            owed += results
            say("已经连续操作了 ${service.longestLoop} 步，先停在这里。要继续请告诉我。")
        } else if (stop) {
            owed += results
        } else {
            step = Step(since = now() + maxOf(SETTLE_MS, wait), settle = true, origin = now(), results = results)
            settled = false
        }
        wait = 0
        proceed()
    }

    @Synchronized
    fun receive(event: JsonObject) {
        val type = event.str("type").orEmpty()
        if (type.startsWith("response.") && type.endsWith(".delta")) turn?.firstToken()
        when (type) {
            "input_audio_buffer.committed" -> {
                turns.removeFirstOrNull()?.let { unheard[event.str("item_id").orEmpty()] = it }
            }

            "conversation.item.created" -> {
                named(event.obj("item") ?: return)
            }

            "conversation.item.input_audio_transcription.completed" -> {
                val spoken = unheard.remove(event.str("item_id").orEmpty()) ?: return
                val said = event.str("transcript").orEmpty().trim()
                // Not when the user has gone on talking or typing since.
                val last = exchanges.lastOrNull()?.spoken === spoken.request
                spoken.turn?.heard(said)
                memory.heard(spoken.request, said)
                // A cough, a door, music.
                if (last && !hearing && reply != Reply.NONE && said.isEmpty()) {
                    resume()
                    moveOn("noise")
                }
            }

            "response.created" -> {
                if (reply == Reply.NONE) overtaken = true
                reply = Reply.RUNNING
                calls.clear()
                words = ""
                if (overtaken) send("response.cancel") {}
            }

            "response.function_call_arguments.done" -> {
                val id = event.str("call_id") ?: return
                val arguments = event.str("arguments").orEmpty()
                calls += Call(id, tools.action(event.str("name").orEmpty(), arguments), arguments)
            }

            "response.text.done" -> {
                words += event.str("text").orEmpty()
            }

            "response.done" -> {
                done(event.obj("response"))
            }

            "error" -> {
                val error = event.obj("error")
                val message = error?.str("message").orEmpty()
                wire.log("qwen: error ${error?.str("code") ?: error?.str("type")} ${message.take(200)}")
                // It does not recover from this.
                if (HARMLESS !in message) log?.trouble(Trouble.SERVICE, message)
                if (STUCK in message) return wire.fail("${service.name}的这次会话卡住了，请重新开始。")
                if (reply == Reply.ASKED && HARMLESS !in message) {
                    reply = Reply.NONE
                    turn?.answered(Answer("refused"))
                    unanswered(message)
                }
            }
        }
    }

    private fun done(response: JsonObject?) {
        val status = response?.str("status")
        val wanted = !overtaken
        overtaken = false
        reply = Reply.NONE
        val took = now() - askedAt
        exchanges.lastOrNull()?.let { it.size += calls.size + if (words.isBlank()) 0 else 1 }
        fun answer() = Answer(status.orEmpty(), calls.map { ToolCall(it.name, it.arguments) }, words, QwenPrices.usage(response))
        if (status == SessionLog.COMPLETED) {
            failures = 0
            wire.log(
                "qwen: ${calls.joinToString("+") { it.name }.ifEmpty { if (words.isBlank()) "nothing" else "words" }} after $took ms" +
                    (seen?.let { ", picture ${now() - it.takenAt} ms old" } ?: "") + if (wanted) "" else ", overtaken",
            )
            if (wanted) return act(answer())
            turn?.answered(answer())
            calls.filter { it.name != "done" }.mapTo(owed) { Result(it.name, problem = INTERRUPTED) }
        } else if (wanted) {
            wire.log("qwen: response $status after $took ms")
            turn?.answered(answer())
            val message = response?.obj("status_details")?.obj("error")?.str("message").orEmpty()
            log?.trouble(Trouble.ANSWER, "$status $message".trim())
            return unanswered(message)
        } else {
            turn?.answered(answer())
        }
        proceed()
    }

    /** The answer is complete: do what it says. */
    private fun act(answer: Answer) {
        ends = calls.isEmpty()
        val commands = mutableListOf<JsonObject>()
        val begun = mutableListOf<Running>()
        val results = mutableListOf<Result>()
        val repairs = mutableListOf<String>()
        var finished = false
        for (call in calls) {
            when (val action = tools.translate(call.name, call.arguments, firstMark = !marked)) {
                is QwenAction.Run -> {
                    if (call.name in QwenTools.SHAPES) marked = true
                    if (action.ends) ends = true
                    val open = action.commands.mapTo(mutableSetOf()) { command -> "${call.id}/${ids++}".also { commands += ready(it, command) } }
                    if (call.name == "say") memory.said(tools.words(call.arguments))
                    begun += Running(call.name, open, tools.outline(call.name, call.arguments))
                }
                is QwenAction.Wait -> {
                    wait = maxOf(wait, action.millis)
                }
                is QwenAction.Refused -> {
                    wire.log("qwen: refused ${call.name}: ${action.reason}")
                    results += Result(call.name, problem = action.reason)
                }

                QwenAction.Done ->
                    // The model trusts what it did more than what it sees: without this it never admitted a dead button.
                    if (unmoved && !doubted) {
                        doubted = true
                        results += Result(call.name, problem = DOUBT)
                    } else {
                        finished = true
                    }
            }
            repairs += tools.repairs
        }
        if (calls.isEmpty() && words.isNotBlank()) {
            val id = "words/${ids++}"
            commands += ready(id, tools.say(words))
            memory.said(words.trim())
            begun += Running(null, mutableSetOf(id), "")
        }
        // "Done" next to an action was said before its result could be seen.
        if (finished && commands.isEmpty() && results.isEmpty()) ends = true
        calls.clear()
        turn?.answered(
            Answer(
                answer.status,
                answer.calls,
                answer.words,
                answer.usage,
                commands = begun.flatMap { it.open },
                refused = results.map { Refusal(it.name, it.problem.orEmpty()) },
                repairs = repairs.distinct(),
            ),
        )
        if (commands.isEmpty()) return finish(results)
        owed += results
        running = begun
        deliver(commands)
    }

    private fun ready(
        id: String,
        command: JsonObject,
    ) = buildJsonObject {
        put("op", "ready")
        put("command_id", id)
        put("input_video_capture_ntp_ms", (seen?.takenAt ?: now()) + NTP_EPOCH_MILLIS)
        put("command", command)
    }

    private fun deliver(commands: List<JsonObject>) =
        wire.deliver(
            buildJsonObject {
                put("type", "computer.commands")
                put("updates", JsonArray(commands))
            },
        )

    /** Words from the phone itself. */
    private fun say(text: String) = deliver(listOf(ready("phone/${ids++}", tools.say(text))))

    private fun unanswered(message: String) {
        calls.clear()
        if (PAYMENT.any { it in message }) return wire.fail("${service.name}拒绝了请求：额度用完、欠费，或没有开通这个模型。请到百炼控制台检查。")
        if (++failures >= MOST_FAILURES) return wire.fail("${service.name}连续 $MOST_FAILURES 次没有回答，会话已结束。")
        say("刚才没有得到回答，请再说一次。")
        proceed()
    }

    /** What was going on belongs to an earlier request. [because] is for the log. */
    private fun moveOn(because: String) {
        if (reply != Reply.NONE || running.isNotEmpty()) turn?.interrupted(because)
        step?.let { owed += it.results }
        step = null
        rounds = 0
        marked = false
        unmoved = false
        doubted = false
        if (running.isNotEmpty()) dropped = true
        if (reply == Reply.NONE || overtaken) return
        overtaken = true
        // Before the service announces the answer it refuses to cancel it.
        if (reply == Reply.RUNNING) send("response.cancel") {}
    }

    /** Asks the model, once everything that the question needs is there. */
    private fun proceed() {
        if (hearing || reply != Reply.NONE || running.isNotEmpty()) return
        if (step == null && texts.isNotEmpty()) step = Step(since = now() - FRESH_MS, settle = false, origin = textAt)
        val step = step ?: return
        val picture = latest?.takeIf { it.takenAt >= step.since && (!step.settle || settled) } ?: return
        val changes = seen?.outline?.let { picture.outline?.changesSince(it) }
        // A small tick is too little for the sketch, and a game says nothing about itself.
        val unchanged = seen?.sketch?.same(picture.sketch) == true && changes?.none != false
        val moved = step.results.any { it.moves }
        if (moved) unmoved = unchanged
        owed += step.results.map { if (unchanged && it.moves) Result(it.name, note = UNCHANGED, outline = it.outline) else it }
        // What was done belongs to the request before this one.
        for (result in owed) result.outline?.let { memory.did(it + if (result.problem != null) FAILED else if (result.note == UNCHANGED) UNMOVED else "") }
        val typed = texts.filter { it.byUser }.joined()
        val record = memory.tell(news = step.spoken || typed != null)

        if (service.remembers) forget() else exchanges.clear()
        // The model still has one just like it.
        val known = shown?.takeIf { it in exchanges }?.picture?.sketch?.identical(picture.sketch) == true
        val report = (owed.map { it.sentence() } + listOfNotNull(SAME.takeIf { known && owed.none { it.note == UNCHANGED } })).joinToString(" ")
        val remarks = owed.filter { it.problem != null || it.note != null }.map { it.sentence() }
        owed.clear()
        val changed = changes?.takeIf { moved && !unchanged }?.told()
        // The first look at what the user is talking about is a sharp one.
        val small = picture.small?.takeIf { step.settle }
        val list = picture.outline?.takeIf { it.rich }
        if (service.remembers) {
            if (!sounds) sound(SILENCE)
            if (!known) send("input_image_buffer.append") { put("image", Base64.getEncoder().encodeToString(small ?: picture.jpeg)) }
            val told =
                listOfNotNull("画面 ${picture.number}。", record, report, changed, list?.let { "控件：\n${it.list()}" })
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
            message("$PHONE $told")
            send("input_audio_buffer.commit") {}
            texts.forEach { message(it.text) }
        }
        seen = picture
        if (texts.isNotEmpty()) interrupted = true
        val request = if (typed != null || step.spoken) memory.asked(typed) else null
        val spoken = request?.takeIf { step.spoken }
        if (!service.remembers) {
            val news = remarks + listOfNotNull(changed?.ifEmpty { null }) + texts.filterNot { it.byUser }.map { it.text }
            wire.question(Question(picture, memory.words, memory.steps, memory.earlier, news))
        }
        val exchange = Exchange(spoken, picture.takeUnless { known }, size = 1 + texts.size, recordDue = true)
        exchanges += exchange
        if (!known) shown = exchange
        turn =
            log?.turn(
                trigger = if (step.spoken) Trigger.VOICE else trigger,
                since = step.origin,
                userText = typed,
                phoneText = listOfNotNull(report.ifEmpty { null }?.let { "$PHONE $it" }, texts.filterNot { it.byUser }.joined()).joinToString("\n").ifEmpty { null },
                pictureTakenAt = picture.takenAt,
                contextFrames = exchanges.count { it.picture != null },
                contextItems = exchanges.sumOf { it.size } + 1,
                sight = Sight(if (known) "none" else if (small != null) "small" else "full", list?.controls?.size, changes?.takeIf { moved }?.boxes?.size),
            )
        // The words are there already, and no transcript will follow.
        if (typed != null && !step.spoken && trigger == Trigger.VOICE) turn?.heard("")
        goingOn = step.settle || trigger == Trigger.RESUMED
        turns.addLast(spoken?.let { Spoken(it, turn) })
        trigger = Trigger.TOOL_RESULT
        texts.clear()
        sounds = false
        this.step = null
        // After speech the clock already runs since its last word.
        if (!step.spoken) askedAt = now()
        reply = Reply.ASKED
        send("response.create") {}
    }

    /** The service has added an item to the conversation. All of them belong to the question under way. */
    private fun named(item: JsonObject) {
        val id = item.str("id") ?: return
        val exchange = exchanges.lastOrNull() ?: return
        val text = (item["content"] as? JsonArray)?.firstOrNull() as? JsonObject
        if (exchange.recordDue && text?.str("type") == "input_text") {
            exchange.recordDue = false
            exchange.record = id
        } else {
            exchange.items += id
        }
    }

    /** Removes old turns from the conversation to make room for a new one, and every record: the next one tells it all. */
    private fun forget() {
        // Words that nobody has written down yet stay.
        val old = exchanges.dropLast(KEPT - 1).filter { it.spoken == null || it.spoken.words != null }
        exchanges.removeAll(old)
        old.flatMap { it.items }.forEach(::delete)
        for (exchange in old + exchanges) exchange.record?.let(::delete).also { exchange.record = null }
    }

    private fun delete(item: String) = send("conversation.item.delete") { put("item_id", item) }

    /** Call this now and then: a dead connection says nothing. */
    @Synchronized
    fun tick() {
        if (reply != Reply.NONE && now() - askedAt > LONGEST_ANSWER_MS) wire.fail("${service.name}很久没有回应，会话已结束。请检查网络。")
    }

    private fun Result.sentence() =
        if (problem != null) "$name 没有执行：$problem" else "$name 已执行。" + note.orEmpty()

    private fun ScreenOutline.Changes.told() =
        if (otherPage) "换了一个页面。" else lines.takeIf { it.isNotEmpty() }?.joinToString("；", "画面变化：", "。").orEmpty()

    private fun List<Text>.joined() = if (isEmpty()) null else joinToString("\n") { it.text }

    private fun message(text: String) {
        send("conversation.item.create") {
            putJsonObject("item") {
                put("type", "message")
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "input_text")
                        put("text", text)
                    }
                }
            }
        }
    }

    private fun sound(pcm: ByteArray) {
        sounds = true
        send("input_audio_buffer.append") { put("audio", Base64.getEncoder().encodeToString(pcm)) }
    }

    private fun send(
        type: String,
        fields: JsonObjectBuilder.() -> Unit,
    ) = wire.send(
        buildJsonObject {
            put("event_id", "event_${ids++}")
            put("type", type)
            fields()
        },
    )

    companion object {
        /** Starts what the phone itself reports, see [QwenPrompt]. */
        const val PHONE = "[Phone]"

        /** Ends a step that did not happen. */
        const val FAILED = "（没成功）"

        /** Ends a step that left the screen as it was. */
        const val UNMOVED = "（画面没变）"

        private const val NTP_EPOCH_MILLIS = 2_208_988_800_000L

        /** Turns that the service holds, the new one included, and with them as many pictures. */
        const val KEPT = 3

        /** A picture taken just before a typed message shows what the user was looking at. */
        private const val FRESH_MS = 1_000L

        /** A tap needs a moment before anything moves. */
        private const val SETTLE_MS = 250L

        /** A video never comes to rest. */
        private const val LONGEST_SETTLE_MS = 1_800L
        private const val LONGEST_ANSWER_MS = 25_000L

        private const val MOST_FAILURES = 3
        private const val LONGEST_NEWS = 200

        /** 200 ms. */
        private val SILENCE = ByteArray(SpeechTurns.BLOCK_BYTES * 5)

        private const val NOT_DONE = "画面已经变了，或共享暂停了。看最新的画面再决定。"
        private const val INTERRUPTED = "用户打断了。"
        private const val BY_HAND = "（用户自己动手操作，停在这里）"
        private const val UNCHANGED = "画面没有变化。"
        private const val SAME = "画面和上一张一样。"
        private const val DOUBT = "上一步之后画面没有变化，要求可能没有完成。再看一眼画面：确实完成了就再调用 done，没做成就用 say 告诉用户。"
        private const val GO_ON = "（刚才只是环境噪音，没有人说话。）继续处理之前的要求："

        /** Their result shows on the screen. */
        private val MOVES = setOf("tap", "double_tap", "long_press", "swipe", "zoom_in", "zoom_out", "type_text", "press_key", "open_app")

        /** The answer was complete before the service heard that nobody wants it. */
        private const val HARMLESS = "Cannot cancel"
        private const val STUCK = "Turn queue overflow"
        private val PAYMENT = listOf("Arrearage", "overdue", "insufficient", "AllocationQuota", "AccessDenied", "Access denied")
    }
}
