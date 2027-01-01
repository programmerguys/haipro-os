package org.agentos.agent.live.skydive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.agentos.agent.live.log.SessionLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveTurnsTest {
    private var clock = 1_000L
    private val lines = mutableListOf<JsonObject>()
    private val log = SessionLog("s", "SKYDIVE", "skydive", "low", null, null, { lines += it }, { clock })
    private val turns = SkydiveTurns(log) { clock }

    private fun commands(
        id: String,
        command: String,
    ) = turns.received(
        Json.parseToJsonElement("""{"type":"computer.commands","updates":[{"op":"partial"},{"op":"ready","command_id":"$id","command":{$command}}]}""").jsonObject,
    )

    private fun execute(id: String) {
        log.started(id)
        clock += 40
        log.executed(id, "x", succeeded = true)
    }

    private fun JsonObject.raw(key: String) = getValue(key).toString()

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test fun typedTextIsKnownAndTheRestIsNotGuessed() {
        log.ready(1)
        turns.typed("打开设置")
        clock += 900
        commands("a", """"type":"computer.click","x":5""")
        execute("a")
        commands("b", """"type":"computer.text","text":"@taku say 好了"""")
        execute("b")
        turns.sent(Json.parseToJsonElement("""{"type":"input.text.append","text":"[Background agent] 找到了"}""").jsonObject)
        commands("c", """"type":"computer.done"""")
        execute("c")
        val (typed, unknown, report) = lines.drop(1)
        assertEquals("text", typed.text("trigger"))
        assertEquals("打开设置", typed.text("user_text"))
        assertEquals("940", typed.raw("e2e_ms"))
        assertEquals("nobody asked, so nobody waited for an answer", "null", typed.raw("response_done_ms"))
        assertEquals("""[{"name":"click","arguments":{"x":5}}]""", typed.raw("tool_calls"))
        assertEquals("null", unknown.raw("trigger"))
        assertEquals("null", unknown.raw("user_text"))
        assertEquals("""[{"name":"say","arguments":{"text":"@taku say 好了"}}]""", unknown.raw("tool_calls"))
        assertEquals("background_agent", report.text("trigger"))
        assertEquals("[Background agent] 找到了", report.text("phone_text"))
    }

    @Test fun whatHoldsUpOrEndsASessionIsWrittenWordForWord() {
        log.ready(1)
        turns.received(Json.parseToJsonElement("""{"type":"computer.label.updated","text":"x"}""").jsonObject)
        val blocked = """{"type":"computer.safety.finished","outcome":"blocked","explanation":"This pays."}"""
        turns.received(Json.parseToJsonElement(blocked).jsonObject)
        log.decided(yes = true, inAdvance = false, "This pays.")
        val (event, decision) = lines.drop(1)
        assertEquals("service_event", event.text("type"))
        assertEquals(blocked, event.raw("event"))
        assertEquals("yes", decision.text("answer"))
        assertEquals("false", decision.raw("in_advance"))
    }

    @Test fun anErrorIsWrittenAndOrdinaryEventsAreNot() {
        log.ready(1)
        turns.received(Json.parseToJsonElement("""{"type":"computer.commands","updates":[]}""").jsonObject)
        turns.received(Json.parseToJsonElement("""{"type":"error","error":{"code":"rate_limit","message":"slow down"}}""").jsonObject)
        assertEquals(listOf("session_start", "error", "service_event"), lines.map { it.text("type") })
        assertTrue("rate_limit slow down" in lines[1].text("message"))
    }
}
