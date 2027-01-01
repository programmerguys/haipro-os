package org.agentos.agent.live.log

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class SessionLogTest {
    private var clock = 1_766_000_000_000L
    private val lines = mutableListOf<JsonObject>()
    private val rates = Rates("CNY", textIn = 1_500, imageIn = 1_500, audioIn = 6_000, textOut = 4_500, audioOut = 12_000)

    private fun log(rates: Rates? = this.rates) =
        SessionLog(
            sessionId = "s1",
            backend = "QWEN",
            model = "some-model",
            effort = null,
            speech = SessionLog.Speech("local", "PHONE", 1.2f),
            rates = rates,
            write = { lines += it },
            now = { clock },
            zone = ZoneId.of("Asia/Shanghai"),
        )

    private fun JsonObject.raw(key: String) = getValue(key).toString()

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun records() = lines.filter { it.text("type") == "turn_record" }

    private fun answer(
        vararg calls: ToolCall,
        words: String = "",
        usage: Usage? = Usage(2_299, 592, 14, 27, 0, 2_932),
        commands: List<String> = emptyList(),
        refused: List<Refusal> = emptyList(),
    ) = Answer("completed", calls.toList(), words, usage, commands, refused)

    @Test fun oneVoiceTurnIsMeasuredFromTheLastWordToTheEndOfTheAction() {
        val log = log()
        log.connected(400, "abcd1234")
        log.ready(700)
        log.captured(takenAt = 5, millis = 61)
        log.captured(takenAt = 6, millis = 99)
        val turn = log.turn(Trigger.VOICE, since = clock - 640, pictureTakenAt = 5, contextFrames = 1, contextItems = 1)
        clock += 300
        turn.heard("打开设置")
        clock += 100
        turn.firstToken()
        clock += 5
        turn.firstToken()
        clock += 45
        turn.answered(answer(ToolCall("tap", """{"target":"设置","point":[500,300]}"""), commands = listOf("c1")))
        assertEquals("not before the phone did it", 1, lines.size)
        clock += 20
        log.started("c1")
        clock += 80
        log.executed("c1", "click", succeeded = true)

        val record = records().single()
        assertEquals(listOf("session_start", "turn_record"), lines.map { it.text("type") })
        assertEquals("61", record.raw("capture_ms"))
        assertEquals("400", record.raw("ttft_ms"))
        assertEquals("450", record.raw("response_done_ms"))
        assertEquals("80", record.raw("action_exec_ms"))
        assertEquals("null", record.raw("tts_first_audio_ms"))
        assertEquals((640 + 550).toString(), record.raw("e2e_ms"))
        assertEquals("voice", record.text("trigger"))
        assertEquals("打开设置", record.text("user_text"))
        assertEquals("""[{"name":"tap","arguments":{"target":"设置","point":[500,300]}}]""", record.raw("tool_calls"))
        assertEquals("""[{"action":"click","status":"ok","reason":null,"ms":80}]""", record.raw("results"))
        assertEquals("false", record.raw("interrupted"))
        assertEquals("2025-12-18T03:33:20+08:00", record.text("at"))
    }

    @Test fun theStartHasEverythingThatIdentifiesTheSession() {
        val log = log()
        log.trouble(Trouble.SERVICE, "early")
        assertTrue("held back until the start is complete", lines.isEmpty())
        log.connected(400, "abcd1234")
        clock += 700
        log.ready(700)
        val start = lines.first()
        assertEquals("session_start", start.text("type"))
        assertEquals("at the press, not when it was ready", "2025-12-18T03:33:20+08:00", start.text("at"))
        for ((key, value) in mapOf("session_id" to "s1", "backend" to "QWEN", "model" to "some-model", "prompt_version" to "abcd1234", "tts_engine" to "local")) {
            assertEquals(key, value, start.text(key))
        }
        assertEquals("400", start.raw("connect_ms"))
        assertEquals("700", start.raw("ready_ms"))
        assertEquals(
            """{"currency":"CNY","per_million_tokens":{"input_text":1.5,"input_image":1.5,"input_audio":6,"output_text":4.5,"output_audio":12}}""",
            start.raw("pricing"),
        )
        assertEquals("error", lines[1].text("type"))
    }

    @Test fun costsAreExactAndAddUp() {
        val log = log()
        log.ready(1)
        repeat(3) { log.turn(Trigger.TEXT, clock, "x", pictureTakenAt = 1).answered(answer()) }
        // 2299 * 1.5 + 592 * 1.5 + 14 * 6 + 27 * 4.5 = 4542 millionths.
        assertEquals("0.004542", records()[0].raw("turn_cost"))
        assertEquals("0.013626", records()[2].raw("session_cost"))
        log.close("COMPLETED", "", 0)
        val summary = lines.last()
        assertEquals("0.013626", summary.raw("session_cost"))
        assertEquals("6897", summary.raw("input_text_tokens"))
        assertEquals("1776", summary.raw("input_image_tokens"))
        assertEquals("42", summary.raw("input_audio_tokens"))
        assertEquals("the service does not say", "null", summary.raw("cached_tokens"))
        assertEquals("8796", summary.raw("total_tokens"))
        assertEquals("0.000012", Rates.money(12_000).toString())
        assertEquals("100", Rates.money(100_000_000_000).toString())
        assertEquals(JsonNull, Rates.money(null))
    }

    @Test fun whatNobodyCountedIsNullAndNotZero() {
        val log = log(rates = null)
        log.ready(1)
        log.turn(trigger = null, since = null).answered(answer(ToolCall("click", "{}"), usage = null))
        log.close("COMPLETED", "", 0)
        for (line in listOf(records().single(), lines.last())) {
            for (key in listOf("input_text_tokens", "input_image_tokens", "input_audio_tokens", "output_text_tokens", "total_tokens", "session_cost", "currency")) {
                assertEquals(key, "null", line.raw(key))
            }
        }
        val record = records().single()
        for (key in listOf("trigger", "user_text", "ttft_ms", "response_done_ms", "e2e_ms")) assertEquals(key, "null", record.raw(key))
        assertEquals("1", lines.last().raw("turns_without_usage"))
    }

    @Test fun aReplyIsCompleteWithItsFirstSound() {
        val log = log()
        log.ready(1)
        val turn = log.turn(Trigger.TEXT, clock, "几点了", pictureTakenAt = 1)
        clock += 500
        turn.answered(answer(ToolCall("say", """{"text":"三点"}"""), commands = listOf("c1")))
        log.started("c1")
        log.spoke()
        log.executed("c1", "say", succeeded = true)
        assertTrue(records().isEmpty())
        clock += 230
        log.audible("local")
        assertEquals("230", records().single().raw("tts_first_audio_ms"))
        assertEquals("730", records().single().raw("e2e_ms"))
        assertEquals("local", records().single().text("tts_voice"))
    }

    @Test fun aMissingSoundOrTranscriptHoldsUpTheOthersOnlyForAMoment() {
        val log = log()
        log.ready(1)
        log.turn(Trigger.VOICE, clock, pictureTakenAt = 1).answered(answer())
        log.turn(Trigger.TOOL_RESULT, clock, pictureTakenAt = 1).answered(answer())
        assertTrue(records().isEmpty())
        val third = log.turn(Trigger.TOOL_RESULT, clock, pictureTakenAt = 1)
        assertEquals("in order", listOf("1", "2"), records().map { it.raw("turn") })
        assertEquals("null", records().first().raw("user_text"))
        third.answered(answer())
        assertEquals(3, records().size)
    }

    @Test fun aTurnWhoseCommandsStillRunIsNeverWrittenEarly() {
        val log = log(rates = null)
        log.ready(1)
        val ids = (1..5).map { "c$it" }
        ids.forEach { log.turn(null, null).answered(answer(ToolCall("click", "{}"), usage = null, commands = listOf(it))) }
        assertTrue(records().isEmpty())
        ids.forEach {
            log.started(it)
            clock += 10
            log.executed(it, "click", succeeded = it != "c3", reason = "too old".takeIf { _ -> it == "c3" })
        }
        assertEquals(listOf("1", "2", "3", "4", "5"), records().map { it.raw("turn") })
        assertEquals("""[{"action":"click","status":"failed","reason":"too old","ms":10}]""", records()[2].raw("results"))
    }

    @Test fun interruptionsNameTheirReasonAndHaveNoEndToEndTime() {
        val log = log()
        log.ready(1)
        val turn = log.turn(Trigger.TEXT, clock, "x", pictureTakenAt = 1)
        turn.interrupted("sound_heard")
        turn.interrupted("noise")
        turn.answered(Answer("cancelled"))
        log.turn(Trigger.TEXT, clock, "y", pictureTakenAt = 1)
        log.close("COMPLETED", "done", 2)
        assertEquals(listOf("sound_heard", "session_ended"), records().map { it.text("interrupt_reason") })
        assertEquals("null", records()[0].raw("e2e_ms"))
        assertEquals("null", records()[1].raw("status"))
        assertEquals("2", lines.last().raw("interrupted_turns"))
        assertEquals("0", lines.last().raw("answers"))
    }

    @Test fun theSummaryHasRatesPercentilesAndTroubles() {
        val log = log()
        log.ready(1)
        for (n in 1..20) {
            val turn = log.turn(Trigger.TOOL_RESULT, clock, pictureTakenAt = 1)
            clock += n * 100
            turn.answered(
                when (n) {
                    1 -> answer(words = "我直接说了")
                    2 -> answer(ToolCall("say", "{}"), refused = listOf(Refusal("say", "缺少 text")))
                    3 -> answer(ToolCall("say", """{"text":"好"}"""))
                    else -> answer(ToolCall("done", "{}"))
                },
            )
        }
        log.trouble(Trouble.SERVICE, "a")
        log.trouble(Trouble.CONNECTION, "b")
        log.close("FAILED", "gone", 7)
        log.close("COMPLETED", "ignored", 0)
        log.trouble(Trouble.SERVICE, "ignored")
        val summary = lines.last()
        assertEquals("session_summary", summary.text("type"))
        assertEquals("FAILED", summary.text("outcome"))
        assertEquals("20", summary.raw("turns"))
        assertEquals("7", summary.raw("actions"))
        assertEquals("21000", summary.raw("duration_ms"))
        assertEquals("""{"p50":1000,"p95":1900,"count":20}""", summary.getValue("latency").jsonObject.raw("response_done_ms"))
        assertEquals("0.05", summary.raw("direct_text_rate"))
        assertEquals("0.5", summary.raw("empty_say_rate"))
        assertEquals("1", summary.raw("errors"))
        assertEquals("1", summary.raw("disconnects"))
        assertEquals("""[{"action":"say","status":"refused","reason":"缺少 text","ms":null}]""", records()[1].raw("results"))
    }

    @Test fun aSessionThatNeverGotReadyStillHasAStartAndAnEnd() {
        log().close("FAILED", "没有网络", 0)
        assertEquals(listOf("session_start", "session_summary"), lines.map { it.text("type") })
        assertEquals("null", lines[0].raw("ready_ms"))
        assertEquals("null", lines[1].raw("direct_text_rate"))
    }

    @Test fun textForAPasswordFieldIsNotKept() {
        val log = log()
        log.ready(1)
        val turn = log.turn(Trigger.TEXT, clock, "这里填 hunter2 然后登录", pictureTakenAt = 1)
        turn.answered(answer(ToolCall("type_text", """{"text":"hunter2","enter":true}"""), commands = listOf("c1")))
        log.started("c1")
        log.typedSecret()
        log.executed("c1", "text", succeeded = true)
        assertFalse("hunter2" in lines.toString())
        assertEquals("这里填 [hidden] 然后登录", records().single().text("user_text"))
        assertEquals("""[{"name":"type_text","arguments":{"text":"[hidden]","enter":true}}]""", records().single().raw("tool_calls"))
    }

    @Test fun aRequestAboutACodeIsMaskedUntilTheNextRequest() {
        val log = log()
        log.ready(1)

        fun type(
            trigger: Trigger,
            said: String?,
            text: String,
        ) = log.turn(trigger, clock, said, pictureTakenAt = 1).answered(answer(ToolCall("type_text", """{"text":"$text"}"""), ToolCall("say", """{"text":"填了$text"}""")))
        type(Trigger.TEXT, "验证码是 4 8 1 5 1 6", "481516")
        type(Trigger.TOOL_RESULT, null, "481516")
        assertFalse(Regex("4 ?8 ?1").containsMatchIn(lines.toString()))
        type(Trigger.TEXT, "搜索天气", "今天天气")
        assertTrue("今天天气" in records()[2].raw("tool_calls"))
    }

    @Test fun argumentsThatAreNotJsonAreKeptAsTheyCame() {
        val log = log()
        log.ready(1)
        log.turn(Trigger.TEXT, clock, "x", pictureTakenAt = 1).answered(answer(ToolCall("tap", """{"point":[5""")))
        val line = Json.parseToJsonElement(lines.last().toString()).jsonObject
        assertEquals("""{"point":[5""", line.getValue("tool_calls").jsonArray.single().jsonObject.text("arguments"))
    }

    @Test fun percentilesAreMeasuredValues() {
        assertEquals(null, SessionLog.percentile(emptyList(), 95))
        assertEquals(7L, SessionLog.percentile(listOf(7), 50))
        assertEquals(2L, SessionLog.percentile(listOf(3, 1, 2), 50))
        assertEquals(95L, SessionLog.percentile((1L..100L).toList(), 95))
    }

    @Test fun everyAnswerIsSpentAtOnceAlsoOneWithoutACount() {
        val spent = mutableListOf<Long>()
        for (rates in listOf(rates, null)) {
            val log = SessionLog("s", "QWEN", "m", null, null, rates, write = {}, now = { clock }, spend = { spent += it })
            log.turn(Trigger.TEXT, clock).answered(answer())
            log.turn(Trigger.TEXT, clock).answered(Answer("cancelled"))
        }
        val cost = 2_299L * 1_500 + 592 * 1_500 + 14 * 6_000 + 27 * 4_500
        assertEquals("nothing where nobody knows the price", listOf(cost, cost), spent)
    }

    @Test fun whatTheModelSawIsCountedButNotQuoted() {
        val log = log()
        log.ready(1)
        log.captured(takenAt = 5, millis = 61, generation = 12, outlineMillis = 8)
        log.turn(Trigger.TOOL_RESULT, clock, pictureTakenAt = 5, sight = Sight("small", controls = 14, changes = 2)).answered(answer())
        log.captured(takenAt = 6, millis = 60)
        log.turn(Trigger.TEXT, clock, pictureTakenAt = 6, sight = Sight("full")).answered(answer())
        log.late()
        log.takenOver()
        val (first, second) = records()
        val keys = listOf("picture", "frame_generation", "outline_controls", "outline_changes", "outline_ms")
        assertEquals(listOf("\"small\"", "12", "14", "2", "8"), keys.map { first.raw(it) })
        assertEquals(listOf("\"full\"", "null", "null", "null", "null"), keys.map { second.raw(it) })
        log.close("COMPLETED", "", 0)
        assertEquals("1", lines.last().raw("late_actions"))
        assertEquals("1", lines.last().raw("taken_over"))
    }
}
