package org.agentos.agent.live.skydive

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveOptionTest {
    private val display = SkydiveDisplay(width = 480, height = 1080, screenWidth = 1080, screenHeight = 2424)

    @Test
    fun `parses single json option with pixel coords and payload`() {
        val specs =
            SkydiveOptionParser.parse(
                """{"id":"memo_1","label":"记录到备忘录","x":240,"y":540,"payload":"明天下午5点吃饭","tone":"primary"}""",
                display,
            )
        assertEquals(1, specs.size)
        val spec = specs.single()
        assertEquals("memo_1", spec.id)
        assertEquals("记录到备忘录", spec.label)
        assertEquals(540, spec.x)
        assertEquals(1212, spec.y)
        assertEquals("明天下午5点吃饭", spec.payload)
        assertEquals("primary", spec.tone)
    }

    @Test
    fun `parses json array of options with normalized coordinates`() {
        val specs =
            SkydiveOptionParser.parse(
                """[{"id":"a","label":"记入备忘录","x":0.5,"y":0.4,"payload":"约饭"},{"id":"b","label":"加到日历","x":0.5,"y":0.5}]""",
                display,
            )
        assertEquals(2, specs.size)
        assertEquals("a", specs[0].id)
        assertEquals("记入备忘录", specs[0].label)
        assertEquals("约饭", specs[0].payload)
        assertEquals("b", specs[1].id)
        assertEquals("加到日历", specs[1].label)
        assertNull(specs[1].payload)
    }

    @Test
    fun `parses shorthand coordinate option syntax`() {
        val specs = SkydiveOptionParser.parse("240,540 记录到备忘录", display)
        assertEquals(1, specs.size)
        assertEquals("记录到备忘录", specs[0].label)
        assertEquals(540, specs[0].x)
        assertEquals(1212, specs[0].y)
        assertEquals("记录到备忘录", specs[0].payload)
    }

    @Test
    fun `parses clear_options target`() {
        assertNull(SkydiveOptionParser.parseClearTarget(""))
        assertNull(SkydiveOptionParser.parseClearTarget("all"))
        assertEquals("memo_1", SkydiveOptionParser.parseClearTarget("memo_1"))
        assertEquals("memo_1", SkydiveOptionParser.parseClearTarget("""{"id":"memo_1"}"""))
    }

    @Test
    fun `option click produces anti-amnesia authorized follow-up message`() {
        val click = SkydiveOptionClick(id = "memo_1", label = "记录到备忘录", payload = "明天下午5点吃饭")
        val msg = click.toFollowUpMessage()
        assertTrue(msg.contains("[User Option Clicked]"))
        assertTrue(msg.contains("memo_1"))
        assertTrue(msg.contains("记录到备忘录"))
        assertTrue(msg.contains("明天下午5点吃饭"))
        assertTrue(msg.contains("explicit user authorization"))
    }

    @Test
    fun `agent places option, receives click, forwards to model, and clears options`() =
        runTest {
            val events = Channel<String>(Channel.UNLIMITED)
            val clicks = Channel<SkydiveOptionClick>(Channel.UNLIMITED)
            val sent = mutableListOf<JsonObject>()
            val shownOptions = mutableListOf<List<SkydiveOptionSpec>>()
            val clearedTargets = mutableListOf<String?>()

            val fakeSession =
                object : SkydiveSession {
                    override val backend = "skydive"
                    override val abilities = SkydiveAbilities(localActions = true)
                    override val events = events
                    override val optionClicks = clicks

                    override suspend fun connect(goal: String) = display

                    override suspend fun stream() = kotlinx.coroutines.awaitCancellation()

                    override fun send(event: String): Boolean {
                        sent += Json.parseToJsonElement(event).jsonObject
                        return true
                    }

                    override fun moveCursor(
                        x: Int,
                        y: Int,
                    ) = Unit

                    override suspend fun perform(command: org.agentos.agent.live.control.ScreenCommandRequest) = Unit

                    override suspend fun showOptions(specs: List<SkydiveOptionSpec>): String {
                        shownOptions += specs
                        return "shown ${specs.size}"
                    }

                    override suspend fun clearOptions(target: String?): String {
                        clearedTargets += target
                        return "cleared"
                    }

                    override suspend fun close() = Unit
                }

            val agent = SkydiveAgent(fakeSession)
            val job = async { agent.run("看看微信") {} }
            runCurrent()

            events.trySend(
                """{"type":"computer.commands","updates":[{"op":"ready","command_id":"opt1","command":{"type":"computer.text","text":"@taku option {\"id\":\"memo_1\",\"label\":\"记录到备忘录\",\"x\":240,\"y\":540,\"payload\":\"明天下午5点吃火锅\"}"}}]}""",
            )
            runCurrent()
            assertEquals(1, shownOptions.size)
            assertEquals("memo_1", shownOptions.single().single().id)

            // User taps the on-screen option pill
            clicks.trySend(SkydiveOptionClick("memo_1", "记录到备忘录", "明天下午5点吃火锅"))
            runCurrent()

            val followUp = sent.single { it["type"]?.jsonPrimitive?.content == "input.text.append" }
            val text = followUp.getValue("text").jsonPrimitive.content
            assertTrue(text.contains("[User Option Clicked]"))
            assertTrue(text.contains("明天下午5点吃火锅"))

            // Model clears remaining options and finishes
            events.trySend("""{"type":"input.accepted","client_event_id":${followUp["event_id"]}}""")
            events.trySend(
                """{"type":"computer.commands","updates":[{"op":"ready","command_id":"clr1","command":{"type":"computer.text","text":"@taku clear_options"}},{"op":"ready","command_id":"bye","command":{"type":"computer.hangup"}}]}""",
            )
            val result = job.await()
            assertEquals(SessionOutcome.COMPLETED, result.outcome)
            assertEquals(listOf<String?>(null), clearedTargets)
        }
}
