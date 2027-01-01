@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.colonelpanic8.freefall.skydive

import io.github.colonelpanic8.freefall.control.ScreenCommandRequest
import io.github.colonelpanic8.freefall.control.ScreenPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveAgentTest {
    private val peer = FakePeer()
    private val agent = SkydiveAgent(peer, currentTimeMillis = { 1_000 })
    private val tap = ready("tap", """"type":"computer.click","button":"left"""")
    private val done = ready("done", """"type":"computer.hangup"""")

    @Test
    fun `replayed IDs and older frames cannot issue a second tap`() =
        runTest {
            val move = ready("move", """"type":"computer.move","x":{"absolute":124},"y":{"relative":-200}""")
            peer.batch(move, tap)
            peer.batch(tap)
            peer.batch(ready("retry", """"type":"computer.click"""", 2_208_988_800_990L))
            peer.batch(done)
            val result = agent.run("Tap one button") {}
            assertEquals(SessionOutcome.COMPLETED, result.outcome)
            assertEquals(listOf("succeeded", "succeeded", "succeeded", "failed", "succeeded"), peer.statuses())
            assertEquals(
                """{"x":248,"y":600}""",
                peer.inputs
                    .single()
                    .params
                    .toString(),
            )
            assertEquals(1, agent.effects)
            assertEquals(1, peer.visuals.size)
            assertTrue(peer.closed)
        }

    @Test
    fun `separate taps without capture timestamps need a post-input frame`() =
        runTest {
            peer.execute = { peer.frameAfterInput = false }
            peer.batch(tap, ready("same-batch", """"type":"computer.click""""))
            peer.batch(ready("next-batch", """"type":"computer.click""""))
            val result = async { agent.run("Tap once") {} }
            runCurrent()
            assertEquals(1, peer.inputs.size)
            assertFalse(result.isCompleted)
            peer.frameAfterInput = true
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
            assertEquals(listOf("succeeded", "failed", "failed", "succeeded"), peer.statuses())
        }

    @Test
    fun `follow-ups interrupt a wait and gate input until input accepted`() =
        runTest {
            peer.batch(ready("sleep", """"type":"computer.sleep","ms":50000"""))
            val result = async { agent.run("One task") {} }
            runCurrent()
            agent.sendFollowUp("Use the bottom option")
            runCurrent()
            val request = peer.sent.first { it["type"]?.jsonPrimitive?.content == "input.text.append" }
            assertEquals("Use the bottom option", request["text"]?.jsonPrimitive?.content)
            peer.event("""{"type":"input.accepted","client_event_id":"other"}""")
            peer.batch(ready("before", """"type":"computer.click""""))
            peer.event("""{"type":"input.accepted","client_event_id":${request["event_id"]}}""")
            peer.batch(tap)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
            assertEquals(listOf("failed", "failed", "succeeded", "succeeded"), peer.statuses())
        }

    @Test
    fun `stop waits for accepted input and skips subsequent inputs`() =
        runTest {
            val writing = CompletableDeferred<Unit>()
            peer.execute = { writing.await() }
            peer.batch(tap, ready("next", """"type":"computer.click""""))
            val result = async { agent.run("Two taps") {} }
            runCurrent()
            assertEquals(1, peer.inputs.size)
            agent.cancel()
            runCurrent()
            assertFalse(peer.closed)
            writing.complete(Unit)
            val ended = result.await()
            assertEquals(SessionOutcome.COMPLETED, ended.outcome)
            assertTrue(peer.closed)
            assertEquals(1, agent.effects)
            assertEquals(1, peer.inputs.size)
        }

    @Test
    fun `safety block stops session and displays stop reason`() =
        runTest {
            peer.event("""{"type":"computer.safety.started"}""")
            peer.batch(tap)
            peer.event("""{"type":"computer.safety.finished","outcome":"blocked","explanation":"private"}""")
            peer.batch(done)
            val result = agent.run("Tap") {}
            assertEquals(SessionOutcome.FAILED, result.outcome)
            assertTrue(peer.closed)
            assertEquals(listOf("OpenAI 已阻止该操作，会话已停止。"), peer.stopReasons)
            assertEquals(emptyList<ScreenCommandRequest>(), peer.inputs)
        }

    @Test
    fun `reply labels update both in-app state and overlay reply peek`() =
        runTest {
            peer.batch(ready("reply", """"type":"computer.ink","tool":"text1","text":"Tap the gear icon","points":["40,90"]"""))
            peer.batch(done)
            val replies = mutableListOf<String>()
            val result = agent.run("Where are settings?") { it.latestReply?.let(replies::add) }
            assertEquals(SessionOutcome.COMPLETED, result.outcome)
            assertEquals("Tap the gear icon", replies.last())
            assertEquals(listOf("Tap the gear icon"), peer.replies)
            assertEquals("Tap the gear icon", (peer.drawn.single() as SkydiveInk.Mark).label)
        }

    @Test
    fun `local @ff zoom executes pinch, requires fresh frame, and rejects malformed @ff without typing`() =
        runTest {
            peer.abilities = SkydiveAbilities(localActions = true)
            peer.execute = { peer.frameAfterInput = false }
            peer.batch(
                ready("z1", """"type":"computer.text","text":"@ff zoom in 250,500""""),
                ready("z2", """"type":"computer.text","text":"@ff zoom in""""),
            )
            peer.batch(ready("z3", """"type":"computer.text","text":"@ff zoom out""""))
            val result = async { agent.run("Zoom in on the map") {} }
            runCurrent()
            assertEquals(1, peer.inputs.size)
            assertEquals("pinch", peer.inputs.single().method)
            assertTrue(peer.visuals.single() is InputVisual.Pinch)
            peer.frameAfterInput = true
            peer.batch(ready("bad", """"type":"computer.text","text":"@ff bogus""""))
            peer.batch(done)
            val ended = result.await()
            assertEquals(SessionOutcome.COMPLETED, ended.outcome)
            assertEquals(listOf("succeeded", "failed", "failed", "failed", "succeeded"), peer.statuses())
            assertEquals(1, peer.inputs.size)
            assertEquals("pinch", ended.steps.first().kind)
        }

    @Test
    fun `system control rejects missing or future capture time and accepts a matching frame`() =
        runTest {
            peer.requiresFrameTime = true
            peer.batch(tap)
            peer.batch(ready("future", """"type":"computer.click"""", 2_208_988_802_001L))
            peer.batch(ready("current", """"type":"computer.click"""", 2_208_988_800_999L))
            peer.batch(done)
            agent.run("Tap once") {}
            assertEquals(1, peer.inputs.size)
            assertEquals(listOf("failed", "failed", "succeeded", "succeeded"), peer.statuses())
        }

    @Test
    fun `tap, type and Enter run as one batch because the keyboard needs no new frame`() =
        runTest {
            peer.execute = {
                peer.frameAfterInput = false
                peer.visibleSinceMillis = null
            }
            peer.batch(
                tap,
                ready("type", """"type":"computer.text","text":"你好""""),
                ready("enter", """"type":"computer.press","key":"return""""),
                ready("tap2", """"type":"computer.click""""),
            )
            peer.batch(done)
            agent.run("Send hello") {}
            assertEquals(listOf("tap", "keyboard/input", "keyboard/key"), peer.inputs.map { it.method })
            // The second tap was aimed at a screen nobody has seen yet.
            assertEquals(listOf("succeeded", "succeeded", "succeeded", "failed", "succeeded"), peer.statuses())
        }

    @Test
    fun `typing stops with the batch when the tap before it was refused`() =
        runTest {
            peer.execute = { throw SkydiveRejected("the tap was interrupted") }
            peer.batch(tap, ready("type", """"type":"computer.text","text":"secret""""))
            peer.batch(done)
            val ended = agent.run("Type") {}
            assertEquals(SessionOutcome.COMPLETED, ended.outcome)
            assertEquals(listOf("tap"), peer.inputs.map { it.method })
            assertEquals(listOf("Not done: the tap was interrupted."), peer.notes)
            assertEquals(0, agent.effects)
            assertEquals(listOf("failed", "failed", "succeeded"), peer.statuses())
        }

    @Test
    fun `nothing is typed once sharing has stopped`() =
        runTest {
            peer.sharing = false
            peer.batch(ready("type", """"type":"computer.text","text":"hello""""), ready("open", """"type":"computer.text","text":"@ff open Maps""""))
            peer.batch(done)
            agent.run("Type") {}
            assertEquals(emptyList<ScreenCommandRequest>(), peer.inputs)
            assertEquals(emptyList<String>(), peer.opened)
        }

    @Test
    fun `speech, apps and close look reach the phone without counting as typing`() =
        runTest {
            peer.batch(
                ready("open", """"type":"computer.text","text":"@ff open 小红书""""),
                ready("look", """"type":"computer.text","text":"@ff look 20,30""""),
                ready("say", """"type":"computer.text","text":"@ff say 打开了""""),
            )
            peer.batch(done)
            val replies = mutableListOf<String>()
            val ended = agent.run("打开小红书") { it.latestReply?.let(replies::add) }
            assertEquals(listOf("小红书"), peer.opened)
            assertEquals(listOf(ScreenPoint(20, 30)), peer.looks)
            assertEquals(listOf("打开了"), peer.said)
            assertEquals("打开了", ended.latestReply)
            assertEquals(emptyList<ScreenCommandRequest>(), peer.inputs)
            assertEquals(emptyList<SkydiveInk>(), peer.drawn)
            assertEquals(1, agent.effects)
        }

    @Test
    fun `a spoken answer still arrives after a failed action, and is drawn when speech is off`() =
        runTest {
            peer.refusal = "no app is called Foo"
            peer.speechProblem = "Speech is off."
            peer.batch(
                ready("open", """"type":"computer.text","text":"@ff open Foo""""),
                ready("say", """"type":"computer.text","text":"@ff say 没找到""""),
            )
            peer.batch(done)
            agent.run("打开 Foo") {}
            assertEquals(listOf("failed", "succeeded", "succeeded"), peer.statuses())
            assertEquals(listOf("Not done: no app is called Foo."), peer.notes)
            assertEquals("没找到", (peer.drawn.single() as SkydiveInk.Mark).label)
        }

    @Test
    fun `a replayed scene action never becomes a tap or a background task`() =
        runTest {
            val instruction = ready("scene-1", """"type":"computer.text","text":"@ff scene 锁住镜头，左手调光"""")
            peer.batch(instruction)
            peer.batch(instruction)
            peer.batch(done)
            agent.run("studio") {}
            assertEquals(listOf("锁住镜头，左手调光"), peer.scenes)
            assertTrue(peer.inputs.isEmpty())
            assertTrue(peer.tasks.isEmpty())
        }

    @Test
    fun `a task goes to the background and its answer comes back without voiding input`() =
        runTest {
            peer.batch(ready("task", """"type":"computer.text","text":"@ff task 查一下明天上海的天气""""))
            val result = async { agent.run("天气") {} }
            runCurrent()
            assertEquals(listOf("查一下明天上海的天气"), peer.tasks)
            assertEquals(0, agent.effects)
            peer.notices.trySend("[Background agent] 晴，8 到 15 度")
            runCurrent()
            val message = peer.sent.single { it["type"]?.jsonPrimitive?.content == "input.text.append" }
            assertEquals("[Background agent] 晴，8 到 15 度", message["text"]?.jsonPrimitive?.content)
            // The service has not accepted the message yet. A tap decided earlier is still the user's request.
            peer.batch(tap)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
            assertEquals(1, peer.inputs.size)
        }

    @Test
    fun `drawn labels make no sound`() =
        runTest {
            peer.batch(ready("ink", """"type":"computer.ink","tool":"text1","text":"在这里","points":["40,90"]"""))
            peer.batch(done)
            agent.run("在哪") {}
            assertEquals(emptyList<String>(), peer.said)
            assertEquals(1, peer.drawn.size)
        }

    @Test
    fun `a touch needs a recent picture while the rest of its batch gets longer`() =
        runTest {
            peer.requiresFrameTime = true
            val now = 2_208_988_801_000L
            val later = SkydiveAgent(peer, currentTimeMillis = { 4_000 })
            peer.batch(ready("old-tap", """"type":"computer.click"""", now))
            peer.batch(ready("typed", """"type":"computer.text","text":"a"""", now))
            peer.batch(ready("untimed", """"type":"computer.text","text":"b""""))
            peer.batch(done)
            later.run("Type") {}
            assertEquals(listOf("keyboard/input"), peer.inputs.map { it.method })
            assertEquals(listOf("failed", "succeeded", "failed", "succeeded"), peer.statuses())
        }

    private fun ready(
        id: String,
        command: String,
        capture: Long = 0,
    ) = """{"op":"ready","command_id":"$id","input_video_capture_ntp_ms":$capture,"command":{$command}}"""

    private class FakePeer : SkydiveSession {
        override val backend = "fixture"
        override var requiresFrameTime = false
        override var abilities = SkydiveAbilities(localActions = true, speech = true)
        override var sharing = true
        override val notices = Channel<String>(Channel.UNLIMITED)
        val said = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val tasks = mutableListOf<String>()
        val scenes = mutableListOf<String>()
        override suspend fun startScene(text: String) {
            scenes += text
        }
        val looks = mutableListOf<ScreenPoint>()
        val notes = mutableListOf<String>()
        var speechProblem: String? = null
        var refusal: String? = null

        override suspend fun speak(text: String): String? = speechProblem.also { if (it == null) said += text }

        override suspend fun openApp(name: String) {
            refusal?.let { throw SkydiveRejected(it) }
            opened += name
        }

        override suspend fun startTask(prompt: String) {
            refusal?.let { throw SkydiveRejected(it) }
            tasks += prompt
        }

        override fun look(at: ScreenPoint) {
            looks += at
        }

        override fun note(text: String) {
            notes += text
        }

        override var streamProblem: String? = null
        override var visibleSinceMillis: Long? = 0L
        override var frameAfterInput = true
        override val events = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JsonObject>()
        val inputs = mutableListOf<ScreenCommandRequest>()
        val visuals = mutableListOf<InputVisual>()
        var closed = false
        var execute: suspend () -> Unit = {}
        val drawn = mutableListOf<SkydiveInk>()
        val labels = mutableListOf<String?>()
        val replies = mutableListOf<String?>()
        val stopReasons = mutableListOf<String>()

        override suspend fun showStopReason(reason: String) {
            stopReasons += reason
        }

        override suspend fun showLabel(text: String?) {
            labels += text
        }

        override suspend fun showReply(text: String?) {
            replies += text
        }

        override suspend fun showInput(visual: InputVisual) {
            visuals += visual
        }

        override suspend fun draw(ink: SkydiveInk): String? {
            drawn += ink
            return null
        }

        fun event(json: String) = events.trySend(json).getOrThrow()

        fun batch(vararg updates: String) = event("""{"type":"computer.commands","updates":[${updates.joinToString()}]}""")

        fun statuses() =
            sent.flatMap { it["results"]?.jsonArray.orEmpty() }.map {
                it.jsonObject
                    .getValue("status")
                    .jsonPrimitive.content
            }

        override suspend fun connect(goal: String) = SkydiveDisplay(500, 1000, 1000, 2000)

        override suspend fun stream(): Nothing = awaitCancellation()

        override fun send(event: String) = sent.add(Json.parseToJsonElement(event).jsonObject)

        override fun moveCursor(
            x: Int,
            y: Int,
        ) = Unit

        override suspend fun perform(command: ScreenCommandRequest) {
            inputs += command
            execute()
        }

        override suspend fun close() {
            closed = true
        }
    }
}
