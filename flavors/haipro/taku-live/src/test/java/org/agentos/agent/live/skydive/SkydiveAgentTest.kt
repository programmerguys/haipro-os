@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.agentos.agent.live.skydive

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
import org.agentos.agent.live.control.ScreenCommandRequest
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.log.Answer
import org.agentos.agent.live.log.SessionLog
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
    fun `the log hears what became of every command`() =
        runTest {
            val lines = mutableListOf<JsonObject>()
            val log = SessionLog("s", "SKYDIVE", "m", null, null, null, { lines += it }, { 0 })
            val ids = listOf("tap", "tap", "late", "say", "odd", "after", "done")
            log.ready(1)
            log.turn(null, null).answered(Answer("completed", commands = ids))
            peer.speechProblem = "Speech is off."
            peer.batch(tap)
            peer.batch(tap)
            peer.batch(ready("late", """"type":"computer.click"""", 2_208_988_800_990L))
            peer.batch(ready("say", """"type":"computer.text","text":"@taku say hi""""))
            peer.batch(ready("odd", """"type":"computer.text","text":"@taku zoom sideways""""), ready("after", """"type":"computer.click""""))
            peer.batch(done)
            SkydiveAgent(peer, currentTimeMillis = { 1_000 }, log = log).run("Tap") {}
            val results = lines.last().getValue("results").jsonArray.map { it.jsonObject }
            assertEquals(
                listOf("click ok", "click failed", "say ok", "text failed", "click failed", "hangup ok"),
                results.map { it.getValue("action").jsonPrimitive.content + " " + it.getValue("status").jsonPrimitive.content },
            )
            val reasons = results.map { it.getValue("reason").jsonPrimitive.content }
            assertEquals("null", reasons[0])
            assertEquals("the picture was too old (capture=990 now=1000 delta_ms=10 service_behind_ms=0)", reasons[1])
            assertEquals("Speech is off.", reasons[2])
            assertEquals("an earlier command did not work", reasons[4])
        }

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

    private val blocked = """{"type":"computer.safety.finished","outcome":"blocked","explanation":"This pays 52 yuan."}"""

    private fun typed() = peer.sent.filter { it["type"]?.jsonPrimitive?.content == "input.text.append" }

    private fun accept() = typed().forEach { peer.event("""{"type":"input.accepted","client_event_id":${it["event_id"]}}""") }

    @Test
    fun `a blocked action asks the user, and their yes lets it happen once`() =
        runTest {
            peer.batch(ready("to", """"type":"computer.move","x":{"absolute":400},"y":{"absolute":900}"""))
            peer.event("""{"type":"computer.safety.started"}""")
            peer.event(blocked)
            val result = async { agent.run("Pay") {} }
            runCurrent()
            assertFalse("the session goes on", peer.closed)
            val question = peer.questions.single()
            assertEquals("This pays 52 yuan.", question.detail)
            assertEquals(ScreenPoint(400, 900), question.at)
            assertFalse(question.auto)
            assertEquals("nothing is agreed to without the user", 0, typed().size)

            // The model may not go on, nor press the button itself. It may still answer.
            peer.batch(ready("sneak", """"type":"computer.click""""), ready("note", """"type":"computer.ink","tool":"text1","text":"等你确认","points":["40,90"]"""))
            runCurrent()
            assertEquals(0, peer.inputs.size)
            assertEquals(listOf("succeeded", "failed", "succeeded"), peer.statuses())

            // The finger on the button is no taking over.
            peer.touches.trySend(1)
            runCurrent()
            peer.decide(true)
            runCurrent()
            assertTrue("\"Allow\"" in typed().single()["text"]!!.jsonPrimitive.content)
            accept()
            peer.batch(ready("pay", """"type":"computer.click""""))
            runCurrent()
            assertEquals(1, peer.inputs.size)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
            assertEquals(emptyList<String>(), peer.stopReasons)
        }

    @Test
    fun `a no and no answer both leave the action undone and the session open`() =
        runTest {
            val result = async { agent.run("Pay") {} }
            for ((answer, word) in listOf(false to "Don't allow", null to "has not answered")) {
                peer.sent.clear()
                peer.event(blocked)
                runCurrent()
                peer.decide(answer)
                runCurrent()
                assertTrue(word in typed().single()["text"]!!.jsonPrimitive.content)
                accept()
            }
            runCurrent()
            assertEquals(0, peer.inputs.size)
            assertFalse(peer.closed)
            peer.batch(tap)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
            assertEquals("what comes next works", 1, peer.inputs.size)
        }

    @Test
    fun `a consent given in advance says what it is and is not repeated`() =
        runTest {
            peer.approvesInAdvance = true
            val result = async { agent.run("Pay") {} }
            peer.event(blocked)
            runCurrent()
            assertTrue(peer.questions.single().auto)
            assertEquals("the user can still say no", 0, typed().size)
            peer.decide(true)
            runCurrent()
            val words = typed().single()["text"]!!.jsonPrimitive.content
            assertTrue(words, "automatic approval" in words && "have not looked" in words && "tapped" !in words)
            accept()
            peer.event(blocked)
            runCurrent()
            assertFalse("the service wants more than that", peer.questions.last().auto)
            assertEquals(2, peer.questions.size)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
        }

    @Test
    fun `a consent spoken aloud takes the question away`() =
        runTest {
            val result = async { agent.run("Pay") {} }
            peer.event(blocked)
            runCurrent()
            peer.event("""{"type":"computer.safety.started"}""")
            peer.event("""{"type":"computer.safety.finished","outcome":"allowed"}""")
            peer.batch(tap)
            runCurrent()
            assertEquals(1, peer.withdrawn)
            assertEquals(1, peer.inputs.size)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
        }

    @Test
    fun `a confirmation the model asks for is answered by the user`() =
        runTest {
            val result = async { agent.run("Send it") {} }
            peer.approvesInAdvance = true
            for ((index, answer) in listOf(true, false, null).withIndex()) {
                peer.sent.clear()
                val confirm = ready("c$index", """"type":"computer.confirm","title":"发送给老王？","ms":500,"x":{"absolute":100},"y":{"absolute":200}""")
                peer.batch(confirm, ready("send$index", """"type":"computer.click""""))
                peer.batch(confirm)
                runCurrent()
                val question = peer.questions.last()
                assertEquals("发送给老王？", question.title)
                assertFalse("only the safety check is agreed to in advance", question.auto)
                assertEquals("time to read", 5_000L, question.millis)
                assertEquals("what was planned behind it does not run ahead", listOf("failed"), peer.statuses())
                peer.decide(answer)
                runCurrent()
                assertEquals(if (answer == true) "succeeded" else "failed", peer.statuses().last())
            }
            assertEquals(3, peer.questions.size)
            peer.batch(ready("c9", """"type":"computer.confirm""""))
            peer.batch(ready("x9", """"type":"computer.confirm.cancel""""))
            runCurrent()
            assertEquals(1, peer.withdrawn)
            assertEquals(0, peer.inputs.size)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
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
    fun `local @taku zoom executes pinch, requires fresh frame, and rejects malformed @taku without typing`() =
        runTest {
            peer.abilities = SkydiveAbilities(localActions = true)
            peer.execute = { peer.frameAfterInput = false }
            peer.batch(
                ready("z1", """"type":"computer.text","text":"@taku zoom in 250,500""""),
                ready("z2", """"type":"computer.text","text":"@taku zoom in""""),
            )
            peer.batch(ready("z3", """"type":"computer.text","text":"@taku zoom out""""))
            val result = async { agent.run("Zoom in on the map") {} }
            runCurrent()
            assertEquals(1, peer.inputs.size)
            assertEquals("pinch", peer.inputs.single().method)
            assertTrue(peer.visuals.single() is InputVisual.Pinch)
            peer.frameAfterInput = true
            peer.batch(ready("bad", """"type":"computer.text","text":"@taku bogus""""))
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
            peer.batch(ready("type", """"type":"computer.text","text":"hello""""), ready("open", """"type":"computer.text","text":"@taku open Maps""""))
            peer.batch(done)
            agent.run("Type") {}
            assertEquals(emptyList<ScreenCommandRequest>(), peer.inputs)
            assertEquals(emptyList<String>(), peer.opened)
        }

    @Test
    fun `speech, apps and close look reach the phone without counting as typing`() =
        runTest {
            peer.batch(
                ready("open", """"type":"computer.text","text":"@taku open 小红书""""),
                ready("look", """"type":"computer.text","text":"@taku look 20,30""""),
                ready("say", """"type":"computer.text","text":"@taku say 打开了""""),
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
    fun `a receipt has only the fields that the service knows`() =
        runTest {
            // With any other field the service answers invalid_event and ends the session. A look once had one.
            peer.batch(
                ready("look", """"type":"computer.text","text":"@taku look 390,50""""),
                ready("inspect", """"type":"computer.inspect","x":{"absolute":20},"y":{"absolute":30}"""),
                ready("open", """"type":"computer.text","text":"@taku open Maps""""),
                ready("say", """"type":"computer.text","text":"@taku say hi""""),
                ready("odd", """"type":"computer.text","text":"@taku zoom sideways""""),
            )
            peer.batch(done)
            agent.run("Look") {}
            assertEquals(listOf("succeeded", "succeeded", "succeeded", "succeeded", "failed", "succeeded"), peer.statuses())
            for (receipt in peer.sent.flatMap { it["results"]?.jsonArray.orEmpty() }.map { it.jsonObject }) {
                val failed = receipt.getValue("status").jsonPrimitive.content == "failed"
                assertEquals(setOf("command_id", "status", "timestamp") + if (failed) setOf("code") else emptySet(), receipt.keys)
            }
        }

    @Test
    fun `turning the phone does not end the session, and old coordinates are refused`() =
        runTest {
            fun at(millis: Long) = 2_208_988_800_000L + millis
            peer.turns.trySend(ScreenTurn(SkydiveDisplay(1000, 500, 2000, 1000), at = 995, words = "[HaiPro] The phone was turned."))
            peer.batch(ready("old", """"type":"computer.click","x":{"absolute":100},"y":{"absolute":400}""", at(990)))
            peer.batch(ready("move", """"type":"computer.move","x":{"absolute":900},"y":{"absolute":400}""", at(996)), ready("new", """"type":"computer.click"""", at(996)))
            peer.batch(done)
            val ended = agent.run("Tap") {}
            assertEquals(SessionOutcome.COMPLETED, ended.outcome)
            assertEquals(listOf("failed", "succeeded", "succeeded", "succeeded"), peer.statuses())
            assertEquals("""{"x":1800,"y":800}""", peer.inputs.single().params.toString())
            val told = peer.sent.single { it["type"]?.jsonPrimitive?.content == "input.text.append" }
            assertEquals("[HaiPro] The phone was turned.", told["text"]?.jsonPrimitive?.content)
        }

    @Test
    fun `a model that counts in shares of the picture is not told that the phone was turned`() =
        runTest {
            peer.turns.trySend(ScreenTurn(SkydiveDisplay(1000, 500, 2000, 1000), at = 995, words = null))
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, agent.run("Wait") {}.outcome)
            assertTrue(peer.sent.none { it["type"]?.jsonPrimitive?.content == "input.text.append" })
        }

    @Test
    fun `a spoken answer still arrives after a failed action, and is drawn when speech is off`() =
        runTest {
            peer.refusal = "no app is called Foo"
            peer.speechProblem = "Speech is off."
            peer.batch(
                ready("open", """"type":"computer.text","text":"@taku open Foo""""),
                ready("say", """"type":"computer.text","text":"@taku say 没找到""""),
            )
            peer.batch(done)
            agent.run("打开 Foo") {}
            assertEquals(listOf("failed", "succeeded", "succeeded"), peer.statuses())
            assertEquals(listOf("Not done: no app is called Foo."), peer.notes)
            assertEquals("没找到", (peer.drawn.single() as SkydiveInk.Mark).label)
        }

    @Test
    fun `a task goes to the background and its answer comes back without voiding input`() =
        runTest {
            peer.batch(ready("task", """"type":"computer.text","text":"@taku task 查一下明天上海的天气""""))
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
            val later = SkydiveAgent(peer, currentTimeMillis = { 7_000 })
            peer.batch(ready("old-tap", """"type":"computer.click"""", now))
            peer.batch(ready("typed", """"type":"computer.text","text":"a"""", now))
            peer.batch(ready("untimed", """"type":"computer.text","text":"b""""))
            peer.batch(done)
            later.run("Type") {}
            assertEquals(listOf("keyboard/input"), peer.inputs.map { it.method })
            assertEquals(listOf("failed", "succeeded", "failed", "succeeded"), peer.statuses())
        }

    @Test
    fun `an app opens by its name, however old the picture`() =
        runTest {
            peer.requiresFrameTime = true
            val agent = SkydiveAgent(peer, currentTimeMillis = { 90_000 })
            peer.batch(ready("old", """"type":"computer.text","text":"@taku open Maps"""", 2_208_988_801_000L))
            peer.batch(ready("untimed", """"type":"computer.text","text":"@taku open Clock""""))
            peer.batch(done)
            agent.run("Open") {}
            assertEquals(listOf("Maps", "Clock"), peer.opened)
            assertEquals(listOf("succeeded", "succeeded", "succeeded"), peer.statuses())
        }

    @Test
    fun `no app opens while the screen is not shared`() =
        runTest {
            peer.sharing = false
            peer.batch(ready("open", """"type":"computer.text","text":"@taku open Maps""""))
            peer.batch(done)
            agent.run("Open") {}
            assertEquals(emptyList<String>(), peer.opened)
            assertEquals(listOf("failed", "succeeded"), peer.statuses())
        }

    @Test
    fun `a service whose clock stood still for hours can still tap`() =
        runTest {
            val slept = 6 * 3_600_000L
            peer.requiresFrameTime = true
            peer.serviceBehind = slept
            val agent = SkydiveAgent(peer, currentTimeMillis = { slept + 2_000 })
            peer.visibleSinceMillis = slept
            peer.batch(ready("tap", """"type":"computer.click"""", 2_208_988_801_000L))
            peer.batch(done)
            agent.run("Tap") {}
            assertEquals(1, peer.inputs.size)
            assertEquals("and the screen is compared with the right picture", slept + 1_000, peer.comparedWith)
        }

    @Test
    fun `a slow connection may tap, and a clock that is a little behind`() =
        runTest {
            peer.requiresFrameTime = true
            val agent = SkydiveAgent(peer, currentTimeMillis = { 6_000 })
            peer.visibleSinceMillis = 0
            peer.batch(ready("slow", """"type":"computer.scroll","dy":10""", 2_208_988_801_500L))
            peer.batch(ready("ahead", """"type":"computer.click"""", 2_208_988_806_400L))
            peer.batch(done)
            agent.run("Tap") {}
            assertEquals(listOf("succeeded", "succeeded", "succeeded"), peer.statuses())
        }

    @Test
    fun `what was planned together may arrive in pieces`() =
        runTest {
            peer.requiresFrameTime = true
            val seen = 2_208_988_800_500L
            peer.execute = { peer.frameAfterInput = false }
            peer.batch(ready("hold", """"type":"computer.hold","key":"cmd"""", seen), ready("all", """"type":"computer.press","key":"a"""", seen), ready("up", """"type":"computer.release"""", seen))
            peer.batch(ready("type", """"type":"computer.text","text":"ToDesk"""", seen))
            peer.batch(ready("tap", """"type":"computer.click"""", seen))
            peer.batch(done)
            agent.run("Search") {}
            assertEquals("only the tap needs a new picture", listOf("succeeded", "succeeded", "succeeded", "succeeded", "failed", "succeeded"), peer.statuses())
        }

    @Test
    fun `an action decided on an outdated picture touches nothing and the model learns why`() =
        runTest {
            peer.execute = { peer.late = { "this part scrolled" } }
            val lines = mutableListOf<JsonObject>()
            val log = SessionLog("s", "QWEN", "m", null, null, null, { lines += it }, { 0 })
            log.ready(1)
            peer.batch(tap)
            peer.batch(ready("late", """"type":"computer.click""""), ready("type", """"type":"computer.text","text":"a""""))
            peer.batch(done)
            SkydiveAgent(peer, currentTimeMillis = { 1_000 }, log = log).run("Tap") {}
            assertEquals("one tap, and nothing is typed into the wrong place", listOf("tap"), peer.inputs.map { it.method })
            assertEquals(listOf("succeeded", "failed", "failed", "succeeded"), peer.statuses())
            assertEquals(listOf("Not done: this part scrolled. Look at the new picture."), peer.notes)
            log.close("COMPLETED", "", 1)
            assertEquals("1", lines.last().getValue("late_actions").toString())
        }

    @Test
    fun `a tap that was taken back counts as late`() =
        runTest {
            peer.execute = { throw SkydiveLate("another window came to the front") }
            val lines = mutableListOf<JsonObject>()
            val log = SessionLog("s", "QWEN", "m", null, null, null, { lines += it }, { 0 })
            peer.batch(tap)
            peer.batch(done)
            val result = SkydiveAgent(peer, currentTimeMillis = { 1_000 }, log = log).run("Tap") {}
            assertEquals(0, result.effects)
            assertEquals(listOf("failed", "succeeded"), peer.statuses())
            assertEquals(listOf("Not done: another window came to the front."), peer.notes)
            log.close("COMPLETED", "", 0)
            assertEquals("1", lines.last().getValue("late_actions").toString())
        }

    @Test
    fun `user touches do not abort a batch or impose a cooldown`() =
        runTest {
            var now = 1_000L
            val agent = SkydiveAgent(peer, currentTimeMillis = { now })
            peer.execute = { peer.touch() }
            peer.stops = true
            peer.batch(tap, ready("type", """"type":"computer.text","text":"a""""), ready("enter", """"type":"computer.press","key":"return""""))
            val result = async { agent.run("Send") {} }
            runCurrent()
            assertEquals(listOf("tap", "keyboard/input", "keyboard/key"), peer.inputs.map { it.method })
            assertEquals(listOf("succeeded", "succeeded", "succeeded"), peer.statuses())
            assertEquals(0, peer.handedOver)
            assertTrue(peer.sent.none { it["type"]?.jsonPrimitive?.content == "input.text.append" })
            now += 300
            peer.touch()
            runCurrent()
            peer.batch(ready("a", """"type":"computer.click""""), ready("b", """"type":"computer.text","text":"@taku open Maps""""))
            runCurrent()
            assertEquals(4, peer.inputs.size)
            assertEquals(listOf("Maps"), peer.opened)
            assertEquals(0, peer.handedOver)
            peer.batch(done)
            assertEquals(SessionOutcome.COMPLETED, result.await().outcome)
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
        val looks = mutableListOf<ScreenPoint>()
        val notes = mutableListOf<String>()
        var speechProblem: String? = null
        var refusal: String? = null

        override suspend fun speak(text: String): String? = speechProblem.also { if (it == null) said += text }

        override suspend fun openApp(name: String) {
            refusal?.let { throw SkydiveRejected(it) }
            opened += name
        }

        override suspend fun startTask(
            prompt: String,
            route: TaskRoute,
        ) {
            refusal?.let { throw SkydiveRejected(it) }
            tasks += prompt
        }

        override fun look(at: ScreenPoint) {
            looks += at
        }

        override fun note(text: String) {
            notes += text
        }

        override val touches = Channel<Long>(Channel.CONFLATED)
        override val turns = Channel<ScreenTurn>(Channel.UNLIMITED)

        /** What the link of this backend answers when the user takes over. */
        var stops: Boolean? = null
        var handedOver = 0
        var late: (ScreenPoint) -> String? = { null }

        fun touch() = touches.trySend(0).getOrThrow()

        override fun takenOver() = stops

        override suspend fun showTakenOver() {
            handedOver++
        }

        var comparedWith = 0L

        override suspend fun late(
            captureMillis: Long,
            at: ScreenPoint,
        ): String? {
            comparedWith = captureMillis
            return late(at)
        }

        var serviceBehind = 0L

        override fun phoneTime(captured: Long) = captured + serviceBehind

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
        val questions = mutableListOf<SkydiveQuestion>()
        var withdrawn = 0
        override var approvesInAdvance = false
        override val decisions = Channel<SkydiveDecision>(Channel.UNLIMITED)

        override suspend fun ask(question: SkydiveQuestion) = questions.add(question)

        override suspend fun unask() {
            withdrawn++
        }

        fun decide(yes: Boolean?) = decisions.trySend(SkydiveDecision(questions.last(), yes))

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
