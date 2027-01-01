package org.agentos.agent.live.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.log.Rates
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.qwen.QwenDialog
import org.agentos.agent.live.qwen.QwenTools
import org.agentos.agent.live.qwen.ScreenPicture
import org.agentos.agent.live.qwen.ScreenSketch
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** The dialog with a service that remembers nothing and cannot hear, the way [LocalBackend] uses it. */
class LocalDialogTest {
    private var clock = 1_000_000L
    private val sent = mutableListOf<String>()
    private val asked = mutableListOf<QwenDialog.Question>()
    private val delivered = mutableListOf<JsonObject>()
    private val lines = mutableListOf<JsonObject>()
    private var failure: String? = null
    private val dialog =
        QwenDialog(
            QwenTools(SkydiveDisplay(500, 1_000, 1_000, 2_000)),
            object : QwenDialog.Wire {
                override fun send(event: JsonObject) {
                    sent += event.str("type")!!
                }

                override fun question(question: QwenDialog.Question) {
                    asked += question
                }

                override fun deliver(event: JsonObject) {
                    delivered += event
                }

                override fun fail(reason: String) {
                    failure = reason
                }

                override fun log(line: String) = Unit
            },
            now = { clock },
            log = SessionLog("s", "LOCAL", "m", null, null, Rates.FREE, { lines += it }, { clock }).also { it.ready(1) },
            service = QwenDialog.Service("局域网模型", remembers = false, longestLoop = 15),
        )

    private fun picture(shade: Int) {
        val luma = ByteBuffer.allocateDirect(500 * 1_000)
        for (i in 0 until luma.capacity()) luma.put(i, shade.toByte())
        dialog.picture(ScreenPicture(byteArrayOf(shade.toByte()), ScreenSketch(luma, 500, 500, 1_000), clock, 1, null))
    }

    private fun receive(json: String) = dialog.receive(Json.parseToJsonElement(json).jsonObject)

    private fun answer(arguments: String) {
        receive("""{"type":"response.created"}""")
        receive("""{"type":"response.text.delta"}""")
        dialog.receive(
            buildJsonObject {
                put("type", "response.function_call_arguments.done")
                put("call_id", "call")
                put("name", "phone")
                put("arguments", arguments)
            },
        )
        receive("""{"type":"response.done","response":{"status":"completed","usage":{"input_tokens":1300,"output_tokens":20,"total_tokens":1320}}}""")
    }

    private fun execute(status: String = "succeeded") {
        val ids = delivered.last()["updates"]!!.jsonArray.joinToString(",") { """{"command_id":"${it.jsonObject.str("command_id")}","status":"$status"}""" }
        dialog.results(Json.parseToJsonElement("""{"results":[$ids]}""").jsonObject)
    }

    private fun rest(shade: Int) =
        repeat(4) {
            clock += 450
            picture(shade)
        }

    @Test fun everyQuestionTellsAllThatCounts() {
        dialog.typed("打开电池", byUser = true)
        assertTrue(dialog.wantsPicture)
        picture(10)
        assertEquals(listOf("response.create"), sent)
        assertEquals("打开电池", asked.single().request)
        assertEquals(emptyList<String>(), asked.single().steps)
        answer("""{"action":"swipe","point":[500,720],"to":[500,300]}""")
        execute()
        rest(90)
        assertEquals(listOf("swipe向上"), asked.last().steps)
        answer("""{"action":"tap","point":[500,100],"text":"电池"}""")
        execute()
        rest(90)
        assertEquals(listOf("swipe向上", "tap 电池${QwenDialog.UNMOVED}"), asked.last().steps)
        answer("""{"action":"done"}""")
        dialog.typed("返回", byUser = true)
        clock += 100
        picture(90)
        assertEquals("返回", asked.last().request)
        assertEquals("打开电池", asked.last().earlier)
        assertEquals(emptyList<String>(), asked.last().steps)
        assertEquals("nothing but questions goes out", setOf("response.create"), sent.toSet())
    }

    @Test fun wordsThatThePhoneHeardAreARequest() {
        dialog.speechStarted()
        assertTrue("so that there is one at once", dialog.wantsPicture)
        clock += 900
        picture(10)
        assertTrue(asked.isEmpty())
        clock += 700
        dialog.said("打开电池", silentFor = 700)
        assertEquals("the picture from while they spoke will do", "打开电池", asked.single().request)
        clock += 1_000
        answer("""{"action":"done"}""")
        val turn = lines.first { it.str("type") == "turn_record" }
        assertEquals("voice", turn.str("trigger"))
        assertEquals("打开电池", turn.str("user_transcript") ?: turn.str("user_text"))
        assertEquals(JsonPrimitive(0), turn["turn_cost"])
        assertEquals(JsonPrimitive(1320), turn["total_tokens"])
    }

    @Test fun whoSpeaksStopsWhatIsGoingOn() {
        dialog.typed("打开电池", byUser = true)
        picture(10)
        receive("""{"type":"response.created"}""")
        dialog.speechStarted()
        assertEquals(listOf("response.create", "response.cancel"), sent)
        receive("""{"type":"response.done","response":{"status":"cancelled"}}""")
        dialog.said("返回", silentFor = 700)
        clock += 100
        picture(10)
        assertEquals("返回", asked.last().request)
        assertTrue(delivered.isEmpty())
    }

    @Test fun aNoiseLetsItGoOn() {
        dialog.typed("打开电池", byUser = true)
        picture(10)
        receive("""{"type":"response.created"}""")
        dialog.speechStarted()
        receive("""{"type":"response.done","response":{"status":"cancelled"}}""")
        dialog.said("", silentFor = 0)
        clock += 100
        picture(10)
        assertEquals(2, asked.size)
        assertEquals("打开电池", asked.last().request)
        assertTrue("打开电池" in asked.last().news.single())
    }

    @Test fun aNoiseInSilenceIsNothing() {
        dialog.speechStarted()
        dialog.said("", silentFor = 0)
        clock += 100
        picture(10)
        assertTrue(asked.isEmpty())
        assertFalse(dialog.wantsPicture)
    }

    @Test fun theUsersFingerEndsTheTask() {
        dialog.typed("一直往下翻", byUser = true)
        picture(10)
        answer("""{"action":"swipe","point":[500,720],"to":[500,300]}""")
        execute()
        assertTrue(dialog.takenOver())
        rest(90)
        assertEquals("it is not asked again", 1, asked.size)
    }

    @Test fun itDoesNotGoOnForever() {
        dialog.typed("随便翻翻", byUser = true)
        picture(10)
        repeat(40) {
            if (failure == null && asked.size == it + 1) {
                answer("""{"action":"tap","point":[${100 + it * 20},500]}""")
                execute()
                rest(if (it % 2 == 0) 200 else 10)
            }
        }
        assertTrue("stopped after ${asked.size}", asked.size in 14..17)
        assertNull("the session goes on", failure)
    }

    @Test fun theUserReadsWhoDoesNotAnswer() {
        dialog.typed("返回", byUser = true)
        picture(10)
        clock += 120_000
        dialog.tick()
        assertTrue(failure!!.startsWith("局域网模型"))
    }
}
