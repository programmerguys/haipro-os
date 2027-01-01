package org.agentos.agent.live.qwen

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.agentos.agent.live.control.ScreenBox
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.UiNode
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

/** The service's side is written the way the real one behaved in tests on 17 December 2026. */
class QwenDialogTest {
    private var clock = 1_000_000L
    private val sent = mutableListOf<JsonObject>()
    private val delivered = mutableListOf<JsonObject>()
    private var failure: String? = null
    private val lines = mutableListOf<JsonObject>()
    private lateinit var log: SessionLog
    private val dialog =
        QwenDialog(
            QwenTools(SkydiveDisplay(500, 1_000, 1_000, 2_000)),
            object : QwenDialog.Wire {
                override fun send(event: JsonObject) {
                    assertFalse("the real service takes eight of these, then nothing more", "function_call_output" in event.toString())
                    sent += event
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
            log = SessionLog("s", "QWEN", "m", null, null, QwenPrices.RATES, { lines += it }, { clock }).also { it.ready(1) }.also { log = it },
        )

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content

    private fun types() = sent.map { it.text("type")!!.removePrefix("input_").removePrefix("conversation.") }

    /** A picture whose content is one shade of grey, and what the apps say about it. */
    private fun picture(
        shade: Int,
        vararg controls: UiNode,
    ) {
        val luma = ByteBuffer.allocateDirect(500 * 1_000)
        for (i in 0 until luma.capacity()) luma.put(i, shade.toByte())
        val outline = if (controls.isEmpty()) null else ScreenOutline.of(listOf(UiNode(ScreenBox(0, 0, 1_000, 2_000), children = controls.toList())), 1_000, 2_000)
        dialog.picture(ScreenPicture(byteArrayOf(shade.toByte()), ScreenSketch(luma, 500, 500, 1_000), clock, NUMBER, outline, SMALL.takeIf { outline?.complete == true }))
    }

    private fun receive(json: String) = dialog.receive(Json.parseToJsonElement(json).jsonObject)

    private fun created() {
        catchUp()
        receive("""{"type":"response.created"}""")
    }

    /** What the service holds, by item ID. It answers later than it is asked, so this runs between the events. */
    private val held = linkedMapOf<String, String>()
    private var read = 0

    private fun catchUp() {
        while (read < sent.size) {
            val event = sent[read++]
            when (event.text("type")) {
                "conversation.item.create" -> hold("input_text", event["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject.text("text")!!)
                "input_audio_buffer.commit" -> hold("input_audio", if (sent.take(read).last { "image" in it || it.text("type") == "response.create" }.containsKey("image")) "picture" else "sound")
                "conversation.item.delete" -> assertTrue("deletes what is there", held.remove(event.text("item_id")) != null)
            }
        }
    }

    private fun hold(
        type: String,
        content: String,
    ) {
        val id = "item$read"
        held[id] = content
        receive("""{"type":"conversation.item.created","item":{"id":"$id","type":"message","role":"user","content":[{"type":"$type"}]}}""")
    }

    private fun call(
        id: String,
        name: String,
        arguments: String = "{}",
    ) {
        held["call-$id"] = name
        receive("""{"type":"conversation.item.created","item":{"id":"call-$id","type":"function_call"}}""")
        dialog.receive(
            buildJsonObject {
                put("type", "response.function_call_arguments.done")
                put("call_id", id)
                put("name", "phone")
                put("arguments", if (arguments == "{}") """{"action":"$name"}""" else arguments.replaceFirst("{", """{"action":"$name","""))
            },
        )
    }

    private fun done(status: String = "completed") = receive("""{"type":"response.done","response":{"status":"$status"}}""")

    private fun transcript(
        item: String,
        text: String,
    ) {
        receive("""{"type":"input_audio_buffer.committed","item_id":"$item"}""")
        receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"$item","transcript":"$text"}""")
    }

    private fun speak(shade: Int = 1) {
        dialog.speechStarted()
        dialog.speech(ByteArray(8))
        clock += 100
        picture(shade)
        clock += 600
        dialog.speechEnded()
    }

    private fun commands() = delivered.last()["updates"]!!.jsonArray.map { it.jsonObject }

    private fun execute(status: String = "succeeded") {
        val ids = commands().joinToString(",") { """{"command_id":"${it.text("command_id")}","status":"$status"}""" }
        dialog.results(Json.parseToJsonElement("""{"results":[$ids]}""").jsonObject)
    }

    /** What the phone told the model, after the number of the picture. */
    private fun told() =
        sent.mapNotNull { it["item"]?.jsonObject?.get("content")?.jsonArray?.single()?.jsonObject?.text("text") }
            .filter { it.startsWith(QwenDialog.PHONE) }
            .map { it.removePrefix("${QwenDialog.PHONE} 画面 $NUMBER。").trim() }
            .onEach { assertFalse(it, it.startsWith(QwenDialog.PHONE)) }

    /** Of that, what came of the last calls. */
    private fun reports() = told().map { it.lines().last() }.filterNot { "的要求：" in it || it.isEmpty() }

    private val tap = """{"text":"a","point":[500,500]}"""

    private fun askedFor() = types().count { it == "response.create" }

    @Test fun aSentenceGoesOutWithItsPictureAfterTheFirstSound() {
        speak()
        assertEquals(listOf("audio_buffer.append", "image_buffer.append", "item.create", "audio_buffer.commit", "response.create"), types())
    }

    @Test fun aLongSentenceBringsOnePictureTheNewest() {
        dialog.speechStarted()
        dialog.speech(ByteArray(8))
        for (shade in listOf(1, 90, 200)) {
            clock += 1_400
            picture(shade)
        }
        assertEquals(0, types().count { it == "image_buffer.append" })
        dialog.speechEnded()
        assertEquals(Base64.getEncoder().encodeToString(byteArrayOf(200.toByte())), sent.single { "image" in it }.text("image"))
    }

    @Test fun nothingIsSentWhileNobodySpeaks() {
        repeat(10) {
            clock += 400
            picture(it)
        }
        assertTrue(sent.isEmpty())
        assertFalse(dialog.wantsPicture)
    }

    @Test fun anActionIsCheckedOnANewPictureOnceTheScreenIsAtRest() {
        speak()
        created()
        call("c1", "tap", tap)
        assertTrue("not before the answer is complete", delivered.isEmpty())
        done()
        val command = commands().single()
        assertEquals("computer.click", command["command"]!!.jsonObject.text("type"))
        assertEquals("aimed at the picture that the model saw", 1_000_100 + 2_208_988_800_000, command["input_video_capture_ntp_ms"]!!.jsonPrimitive.long)
        sent.clear()
        execute()
        clock += 100
        picture(50)
        clock += 400
        picture(90)
        assertTrue("still moving", sent.isEmpty())
        clock += 400
        picture(90)
        assertEquals("the record before this one goes", listOf("item.delete", "audio_buffer.append", "image_buffer.append", "item.create", "audio_buffer.commit", "response.create"), types())
        assertEquals("tap 已执行。", reports().single())
    }

    @Test fun theModelIsToldThatNothingMoved() {
        speak(1)
        created()
        call("c1", "tap", tap)
        done()
        execute()
        repeat(2) {
            clock += 400
            picture(1)
        }
        assertEquals("tap 已执行。画面没有变化。", reports().single())
        assertEquals(2, askedFor())
    }

    @Test fun doneIsDoubtedOnceWhenTheLastActionMovedNothing() {
        speak(1)
        created()
        call("c1", "tap", tap)
        done()
        execute()
        fun look() = repeat(2) {
            clock += 400
            picture(1)
        }
        look()
        created()
        call("c2", "done")
        done()
        look()
        assertTrue(reports().last().startsWith("done 没有执行："))
        assertEquals(3, askedFor())
        created()
        call("c3", "done")
        done()
        look()
        assertEquals("the second time it is believed", 3, askedFor())
    }

    @Test fun aTaskForTheBackgroundAgentIsNotExpectedToMoveTheScreen() {
        speak(1)
        created()
        call("c1", "run_task", """{"text":"查天气"}""")
        done()
        dialog.note("It has the task.")
        execute()
        repeat(2) {
            clock += 400
            picture(1)
        }
        assertEquals("run_task 已执行。It has the task. 画面和上一张一样。", reports().single())
    }

    @Test fun aVideoDoesNotHoldUpTheNextStep() {
        speak()
        created()
        call("c1", "tap", tap)
        done()
        execute()
        repeat(6) {
            clock += 420
            picture(it * 40)
        }
        assertEquals(2, askedFor())
    }

    @Test fun sayingSomethingOrBeingDoneWaitsForTheUser() {
        for ((name, arguments) in listOf("say" to """{"text":"要发送吗？"}""", "done" to "{}")) {
            speak()
            val before = askedFor()
            created()
            call("c-$name", name, arguments)
            done()
            if (name == "say") execute()
            repeat(6) {
                clock += 420
                picture(it * 40)
            }
            assertEquals(name, before, askedFor())
            speak(100)
            assertTrue("nothing worth reporting", reports().isEmpty())
            created()
            done()
        }
    }

    @Test fun doneNextToAnActionIsCheckedFirst() {
        speak()
        created()
        call("c1", "tap", tap)
        call("c2", "done")
        done()
        execute()
        repeat(3) {
            clock += 420
            picture(120)
        }
        assertEquals(2, askedFor())
        assertEquals("tap 已执行。", reports().single())
    }

    @Test fun wordsWithoutACallAreSpoken() {
        speak()
        created()
        receive("""{"type":"response.text.done","text":"今天是星期四。"}""")
        done()
        assertEquals("@taku say 今天是星期四。", commands().single()["command"]!!.jsonObject.text("text"))
        execute()
        assertTrue(reports().isEmpty())
        assertEquals(1, askedFor())
    }

    @Test fun theReasonOfAFailureReachesTheModel() {
        speak()
        created()
        call("c1", "open_app", """{"text":"不存在"}""")
        done()
        dialog.note("Not done: no app with this name.")
        execute("failed")
        repeat(2) {
            clock += 400
            picture(1)
        }
        assertEquals("open_app 没有执行：Not done: no app with this name. 画面和上一张一样。", reports().single())
    }

    @Test fun aCallThatCannotBeReadIsSentBackWithoutTouchingThePhone() {
        speak()
        created()
        call("c1", "tap", """{"point":[500,5000]}""")
        done()
        assertTrue(delivered.isEmpty())
        repeat(2) {
            clock += 400
            picture(1)
        }
        assertEquals("tap 没有执行：坐标超出 0 到 1000 画面和上一张一样。", reports().single())
        assertEquals(2, askedFor())
    }

    @Test fun talkingDuringAnAnswerCancelsItAndNothingOfItRuns() {
        speak()
        created()
        dialog.speechStarted()
        assertEquals("response.cancel", types().last())
        // What is left of the call is cut off.
        call("c1", "tap", """{"text": "推理""")
        done("cancelled")
        assertTrue(delivered.isEmpty())
        assertTrue("the service has forgotten the call", reports().isEmpty())
        dialog.speech(ByteArray(8))
        clock += 300
        picture(1)
        dialog.speechEnded()
        assertEquals(2, askedFor())
    }

    @Test fun anAnswerIsCancelledOnlyAfterItWasAnnounced() {
        speak()
        dialog.speechStarted()
        assertFalse("response.cancel" in types())
        created()
        assertEquals("response.cancel", types().last())
        dialog.speech(ByteArray(8))
        clock += 300
        picture(1)
        dialog.speechEnded()
        assertEquals("one answer at a time", 1, askedFor())
        done("cancelled")
        assertEquals(2, askedFor())
    }

    @Test fun anAnswerThatWasAlreadyCompleteIsAnsweredAsInterrupted() {
        speak()
        created()
        call("c1", "tap", tap)
        dialog.speechStarted()
        done()
        assertTrue(delivered.isEmpty())
        dialog.speechDropped()
        speak()
        assertEquals("tap 没有执行：用户打断了。 画面和上一张一样。", reports().single())
    }

    @Test fun talkingWhileThePhoneActsEndsTheOldRequest() {
        speak()
        created()
        call("c1", "tap", tap)
        done()
        dialog.speechStarted()
        dialog.speech(ByteArray(8))
        execute()
        repeat(6) {
            clock += 420
            picture(it * 40)
        }
        assertEquals(1, askedFor())
        dialog.speechEnded()
        assertEquals("tap 已执行。", reports().single())
        assertEquals(2, askedFor())
    }

    @Test fun noiseIsNotARequest() {
        speak()
        transcript("i1", "")
        created()
        assertEquals("response.cancel", types().last())
        done("cancelled")
        clock += 400
        picture(1)
        assertEquals(1, askedFor())
        assertNull(failure)
    }

    @Test fun noiseDoesNotEndATaskUnderWay() {
        speak()
        transcript("i1", "打开蓝牙")
        created()
        call("c1", "tap", tap)
        done()
        execute()
        speak()
        transcript("i2", "")
        created()
        done("cancelled")
        clock += 100
        picture(1)
        assertEquals(3, askedFor())
        assertTrue(sent.mapNotNull { it["item"]?.jsonObject }.last().toString().contains("继续处理之前的要求：“打开蓝牙”"))
    }

    @Test fun theSilenceOfAStepIsNotMistakenForNoise() {
        speak()
        transcript("i1", "打开蓝牙")
        created()
        call("c1", "tap", tap)
        done()
        execute()
        repeat(2) {
            clock += 400
            picture(90)
        }
        transcript("i2", "")
        created()
        assertFalse("response.cancel" in types())
    }

    @Test fun aTypedRequestInterruptsAndBringsItsPicture() {
        dialog.typed("打开计算器", byUser = true)
        assertTrue(dialog.wantsPicture)
        assertTrue(sent.isEmpty())
        picture(1)
        assertEquals(listOf("audio_buffer.append", "image_buffer.append", "item.create", "audio_buffer.commit", "item.create", "response.create"), types())
        created()
        dialog.typed("不对，打开相机", byUser = true)
        assertEquals("response.cancel", types().last())
        done("cancelled")
        assertEquals(2, askedFor())
    }

    @Test fun aBackgroundAnswerWaitsForItsTurn() {
        speak()
        created()
        dialog.typed("[Background agent] 明天晴。", byUser = false)
        assertFalse("response.cancel" in types())
        call("c1", "done")
        done()
        clock += 400
        picture(1)
        assertEquals(2, askedFor())
    }

    @Test fun aClosedMicrophoneForgetsHalfASentence() {
        dialog.speechStarted()
        dialog.speech(ByteArray(8))
        dialog.speechDropped()
        assertEquals("audio_buffer.clear", types().last())
        clock += 400
        picture(1)
        assertEquals(0, askedFor())
    }

    @Test fun anEndlessTaskStopsAndSaysSo() {
        speak()
        repeat(40) { step ->
            if (askedFor() != step + 1) return@repeat
            created()
            call("c$step", "tap", tap)
            done()
            execute()
            repeat(2) {
                clock += 400
                picture(step % 2 * 100)
            }
        }
        assertEquals(31, askedFor())
        assertTrue(commands().single()["command"]!!.jsonObject.text("text")!!.contains("30 步"))
    }

    @Test fun aMissingAnswerIsAdmittedAndTheThirdEndsTheSession() {
        repeat(3) {
            assertNull(failure)
            speak()
            created()
            done("failed")
        }
        assertTrue(failure!!.contains("3 次"))
        assertEquals("told twice", 2, delivered.size)
    }

    @Test fun aRefusedQuestionCountsAsAMissingAnswerAndALateOneIsDropped() {
        speak()
        receive("""{"type":"error","error":{"type":"invalid_request_error","message":"Cannot cancel response"}}""")
        assertTrue(delivered.isEmpty())
        receive("""{"type":"error","error":{"code":"InternalError","message":"Something broke"}}""")
        assertEquals(1, delivered.size)
        created()
        assertEquals("response.cancel", types().last())
    }

    @Test fun anEmptyAccountIsSaidPlainly() {
        speak()
        receive("""{"type":"error","error":{"code":"Arrearage","message":"Arrearage: your account is overdue"}}""")
        assertTrue(failure!!.contains("欠费"))
    }

    @Test fun aStuckSessionEndsAtOnce() {
        speak()
        receive("""{"type":"error","error":{"type":"invalid_request_error","message":"Turn queue overflow: capacity=8"}}""")
        assertTrue(failure!!.contains("重新开始"))
    }

    @Test fun aDeadConnectionEndsTheSession() {
        speak()
        clock += 20_000
        dialog.tick()
        assertNull(failure)
        clock += 10_000
        dialog.tick()
        assertTrue(failure!!.contains("没有回应"))
    }

    // What the service still holds, which is what it bills.

    /** One more step of a task: an answer that taps, and what the screen shows then. */
    private fun step(
        number: Int,
        target: String = "第 $number 个",
    ) {
        created()
        call("s$number", "tap", """{"text":"$target","point":[500,500]}""")
        done()
        execute()
        repeat(2) {
            clock += 400
            picture(40 + number % 2 * 100)
        }
    }

    @Test fun aLongTaskNeverHoldsMoreThanThreePictures() {
        dialog.typed("算 1 加到 10", byUser = true)
        picture(1)
        for (number in 1..20) {
            step(number)
            catchUp()
            assertEquals(minOf(number + 1, 3), held.values.count { it == "picture" })
            assertEquals("one record", 1, held.values.count { it.startsWith(QwenDialog.PHONE) })
            assertTrue("in all", held.size <= 3 * 2 + 1 + 1)
        }
        assertFalse("the request itself went long ago", "算 1 加到 10" in held.values)
        val record = told().last()
        assertTrue(record, record.startsWith("现在的要求：“算 1 加到 10”。已经做过：tap 第 1 个，tap 第 2 个，"))
        assertTrue(record, record.endsWith("tap 第 20 个。\ntap 已执行。"))
    }

    @Test fun aSpokenRequestIsHeldUntilItsWordsAreKnown() {
        speak()
        receive("""{"type":"input_audio_buffer.committed","item_id":"i1"}""")
        catchUp()
        val sound = held.keys.last()
        assertEquals("picture", held[sound])
        (1..4).forEach(::step)
        catchUp()
        assertTrue(sound in held)
        receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"i1","transcript":"打开蓝牙"}""")
        step(5)
        catchUp()
        assertFalse(sound in held)
        assertTrue(told().last().startsWith("现在的要求：“打开蓝牙”。已经做过：tap 第 1 个"))
    }

    @Test fun anAnswerToAQuestionIsUnderstoodWithoutTheQuestion() {
        dialog.typed("给小林发消息说我晚到", byUser = true)
        picture(1)
        step(1, "小林")
        created()
        call("c9", "say", """{"text":"现在发送吗？"}""")
        done()
        execute()
        dialog.typed("发", byUser = true)
        picture(200)
        assertEquals("以前的要求：“给小林发消息说我晚到”。已经做过：tap 小林。你对用户说过：“现在发送吗？”。", told().last().lines().first())
        created()
        call("c10", "done")
        done()
        dialog.typed("再发一次", byUser = true)
        picture(220)
        assertEquals(2, told().last().lines().count { it.startsWith("以前的要求：") })
    }

    @Test fun whatWasTypedIsNotRepeated() {
        dialog.typed("登录", byUser = true)
        picture(1)
        created()
        call("c1", "type_text", """{"text":"hunter2"}""")
        done()
        execute()
        repeat(2) {
            clock += 400
            picture(90)
        }
        assertTrue(told().last().contains("type_text（7 个字）"))
        assertFalse(told().any { "hunter2" in it })
    }

    @Test fun aPictureThatShowsNothingNewIsNotSentAgainWhileTheServiceHoldsIt() {
        speak(1)
        transcript("i", "好")
        val pictures = mutableListOf(types().count { it == "image_buffer.append" })
        repeat(4) {
            created()
            call("c$it", "done")
            done()
            speak(1)
            transcript("i", "好")
            pictures += types().count { it == "image_buffer.append" }
        }
        assertEquals("twice spared, then the service has forgotten it", listOf(1, 1, 1, 2, 2), pictures)
        assertEquals("画面和上一张一样。", reports().first())
        catchUp()
        assertTrue("picture" in held.values)
    }

    @Test fun aNoiseIsNotRemembered() {
        dialog.typed("打开蓝牙", byUser = true)
        picture(1)
        receive("""{"type":"input_audio_buffer.committed","item_id":"i0"}""")
        step(1)
        receive("""{"type":"input_audio_buffer.committed","item_id":"i0"}""")
        created()
        speak(2)
        done("cancelled")
        transcript("i1", "")
        created()
        done("cancelled")
        clock += 400
        picture(3)
        assertTrue(told().last(), told().last().startsWith("现在的要求：“打开蓝牙”。已经做过：tap 第 1 个。"))
        assertEquals(0, told().last().lines().count { it.startsWith("以前的要求：") })
    }

    @Test fun theAnswerOfTheBackgroundAgentIsRemembered() {
        dialog.typed("明天天气怎么样", byUser = true)
        picture(1)
        created()
        call("c1", "done")
        done()
        dialog.typed("[Background agent] 明天晴。", byUser = false)
        clock += 400
        picture(90)
        assertTrue(told().last().contains("收到“[Background agent] 明天晴。”"))
    }

    // What the apps say about their screen.

    private fun row(
        at: Int,
        name: String,
        checked: Boolean? = null,
    ) = UiNode(ScreenBox(0, at, 1_000, at + 100), text = name, clickable = true, checkable = checked != null, checked = checked == true)

    private fun settings(wifi: Boolean) = arrayOf(row(200, "WLAN", wifi), row(400, "蓝牙", false), row(600, "热点", false), row(800, "显示"))

    /** One more tap, and the settings page it leads to. */
    private fun tapped(
        shade: Int,
        vararg controls: UiNode,
    ) {
        created()
        call("c", "tap", tap)
        done()
        execute()
        repeat(2) {
            clock += 400
            picture(shade, *controls)
        }
    }

    private fun pictures() = sent.mapNotNull { it.text("image") }.map { Base64.getDecoder().decode(it).toList() }

    @Test fun theControlsComeWithThePictureAndOnlyTheNewestListIsKept() {
        dialog.typed("打开 WLAN", byUser = true)
        picture(1, *settings(wifi = false))
        assertEquals("控件：\nWLAN[关] 500,125\n蓝牙[关] 500,225\n热点[关] 500,325\n显示 500,425", told().single())
        for (i in 1..4) {
            tapped(40 + i % 2 * 100, *settings(wifi = i % 2 == 1))
            catchUp()
            val list = held.values.single { "控件：" in it }
            assertTrue(list, (if (i % 2 == 1) "WLAN[开]" else "WLAN[关]") in list)
        }
    }

    @Test fun theFirstLookIsSharpAndTheStepsAfterItAreSmall() {
        dialog.typed("打开 WLAN", byUser = true)
        picture(1, *settings(wifi = false))
        tapped(90, *settings(wifi = true))
        assertEquals(listOf(listOf<Byte>(1), SMALL.toList()), pictures())
        // An app that says nothing about itself has to be seen.
        tapped(120)
        assertEquals(listOf<Byte>(120), pictures().last())
        assertFalse("控件" in told().last())
    }

    @Test fun theModelReadsWhatItsActionChanged() {
        dialog.typed("打开 WLAN", byUser = true)
        picture(1, *settings(wifi = false))
        tapped(90, *settings(wifi = true))
        assertEquals(listOf("tap 已执行。", "画面变化：WLAN：“关”变成“开”。", "控件："), told().last().lines().subList(1, 4))
        tapped(40, row(300, "名称"), row(500, "密码"), row(700, "安全性"), row(900, "连接"), row(1_100, "取消"))
        assertEquals("换了一个页面。", told().last().lines()[2])
    }

    @Test fun aTickTooSmallForThePictureIsAChange() {
        dialog.typed("打开 WLAN", byUser = true)
        picture(90, *settings(wifi = false))
        tapped(90, *settings(wifi = true))
        assertTrue(told().last(), "画面变化" in told().last() && "没有变化" !in told().last())
        tapped(90, *settings(wifi = true))
        assertTrue(told().last(), "画面变化" !in told().last() && "没有变化" in told().last())
    }

    // The user's own hand.

    /** A task whose first action has been carried out and checked: the model is thinking about the second one. */
    private fun underWay() {
        dialog.typed("打开蓝牙", byUser = true)
        picture(1)
        step(1, "设置")
        created()
    }

    private fun nothingMoreIsAsked() {
        val asked = askedFor()
        repeat(6) {
            clock += 400
            picture(it * 20)
        }
        assertEquals(asked, askedFor())
    }

    @Test fun aTouchCancelsTheNextStepWhileTheModelThinks() {
        underWay()
        assertTrue(dialog.takenOver())
        assertEquals("response.cancel", types().last())
        val before = delivered.size
        call("late", "tap", tap)
        done()
        assertEquals("a call that was already on its way is dropped", before, delivered.size)
        nothingMoreIsAsked()
        assertFalse("once is enough", dialog.takenOver())
        log.close("COMPLETED", "", 0)
        assertEquals("user_touched", records().last().text("interrupt_reason"))
    }

    @Test fun aTouchWhileThePhoneActsEndsTheTask() {
        dialog.typed("打开蓝牙", byUser = true)
        picture(1)
        created()
        call("c1", "tap", tap)
        done()
        assertTrue(dialog.takenOver())
        execute("failed")
        nothingMoreIsAsked()
    }

    @Test fun aTouchBeforeTheScreenHasSettledEndsTheTaskAndTheUserCanGoOnFromThere() {
        dialog.typed("打开蓝牙", byUser = true)
        picture(1)
        created()
        call("c1", "tap", """{"text":"设置","point":[500,500]}""")
        done()
        execute()
        clock += 100
        assertTrue(dialog.takenOver())
        nothingMoreIsAsked()
        dialog.typed("继续", byUser = true)
        picture(120)
        val record = told().last().lines().first()
        assertTrue(record, record.startsWith("以前的要求：“打开蓝牙”。已经做过：") && "tap 设置" in record && "用户自己动手操作" in record)
    }

    @Test fun aTouchLeavesAQuestionAloneThatTheUserHasJustAsked() {
        speak()
        assertFalse(dialog.takenOver())
        created()
        assertFalse(dialog.takenOver())
        call("c1", "say", """{"text":"这是时钟。"}""")
        done()
        assertFalse("words need no screen", dialog.takenOver())
        assertEquals(1, commands().size)
    }

    @Test fun nobodyHasToBeStoppedWhenNothingIsGoingOn() {
        assertFalse(dialog.takenOver())
        dialog.typed("打开蓝牙", byUser = true)
        picture(1)
        created()
        call("c1", "done")
        done()
        assertFalse(dialog.takenOver())
    }

    @Test fun aTaskThatANoiseHeldUpDoesNotGoOnAfterATouch() {
        underWay()
        repeat(2) { receive("""{"type":"input_audio_buffer.committed","item_id":"i0"}""") }
        speak(2)
        done("cancelled")
        transcript("i1", "")
        created()
        assertTrue(dialog.takenOver())
        done("cancelled")
        nothingMoreIsAsked()
    }

    // What the log hears.

    private fun records() = lines.filter { it.text("type") == "turn_record" }

    private fun JsonObject.raw(key: String) = getValue(key).toString()

    /** The agent does what it was told, the way SkydiveAgent reports it. */
    private fun carryOut(succeeded: Boolean = true) {
        for (command in commands()) {
            log.started(command.text("command_id")!!)
            clock += 60
            log.executed(command.text("command_id")!!, "click", succeeded)
        }
        execute(if (succeeded) "succeeded" else "failed")
    }

    private fun answerWith(usage: String) = receive("""{"type":"response.done","response":{"status":"completed","usage":$usage}}""")

    @Test fun aSpokenRequestAndItsNextStepAreTwoTurns() {
        speak()
        transcript("i1", "点一下等号")
        clock += 400
        receive("""{"type":"response.function_call_arguments.delta","delta":"{"}""")
        created()
        call("c1", "tap", """{"x":[500,500]}""")
        clock += 50
        answerWith(
            """{"total_tokens":2932,"input_tokens":2905,"output_tokens":27,"input_tokens_details":{"text_tokens":2299,"audio_tokens":14,"video_tokens":592},"output_tokens_details":{"text_tokens":27}}""",
        )
        carryOut()
        repeat(2) {
            clock += 400
            picture(90)
        }
        created()
        call("c2", "done")
        done()

        val (first, second) = records()
        assertEquals("voice", first.text("trigger"))
        assertEquals("点一下等号", first.text("user_text"))
        assertEquals("400", first.raw("ttft_ms"))
        assertEquals("450", first.raw("response_done_ms"))
        assertEquals("from the last word", (640 + 450 + 60).toString(), first.raw("e2e_ms"))
        assertEquals("592", first.raw("input_image_tokens"))
        assertEquals("0.004542", first.raw("turn_cost"))
        assertEquals("""["pair_in_x"]""", first.raw("repairs"))
        assertEquals("1", first.raw("context_frames"))
        assertEquals("sentence and record", "2", first.raw("context_items"))
        assertEquals("\"full\"", first.raw("picture"))
        assertEquals("tool_result", second.text("trigger"))
        assertEquals("[Phone] tap 已执行。", second.text("phone_text"))
        assertEquals("no count for it", "null", second.raw("turn_cost"))
        assertEquals("2", second.raw("context_frames"))
        assertEquals("sentence, call, report, picture", "4", second.raw("context_items"))
        assertEquals("""[{"name":"done","arguments":{"action":"done"}}]""", second.raw("tool_calls"))
    }

    @Test fun theLogTellsPlainTextAndEmptySpeechApart() {
        dialog.typed("几点了", byUser = true)
        picture(1)
        created()
        receive("""{"type":"response.text.done","text":"三点"}""")
        done()
        carryOut()
        dialog.typed("再说一次", byUser = true)
        picture(1)
        created()
        call("c1", "say")
        done()
        val (direct, empty) = records()
        assertEquals("true", direct.raw("direct_text"))
        assertEquals("三点", direct.text("text"))
        assertEquals("text", direct.text("trigger"))
        assertEquals("true", empty.raw("empty_say"))
        assertEquals("""[{"action":"say","status":"refused","reason":"缺少 text","ms":null}]""", empty.raw("results"))
    }

    @Test fun aNoiseIsNamedAsTheReasonForAnInterruption() {
        dialog.typed("打开蓝牙", byUser = true)
        picture(1)
        receive("""{"type":"input_audio_buffer.committed","item_id":"i0"}""")
        created()
        speak(2)
        done("cancelled")
        transcript("i1", "")
        clock += 10
        picture(3)
        val interrupted = records().first()
        assertEquals("sound_heard", interrupted.text("interrupt_reason"))
        assertEquals("cancelled", interrupted.text("status"))
        created()
        done("cancelled")
        repeat(2) {
            clock += 400
            picture(3)
        }
        created()
        call("c1", "done")
        done()
        val (noise, resumed) = records().drop(1)
        assertEquals("", noise.text("user_text"))
        assertEquals("noise", noise.text("interrupt_reason"))
        assertEquals("resumed", resumed.text("trigger"))
        assertTrue(resumed.text("phone_text")!!.endsWith("继续处理之前的要求：“打开蓝牙”"))
    }

    @Test fun anErrorEndsItsTurn() {
        dialog.typed("x", byUser = true)
        picture(1)
        receive("""{"type":"error","error":{"code":"invalid_value","message":"bad"}}""")
        assertEquals("refused", records().single().text("status"))
        assertEquals("bad", lines.single { it.text("type") == "error" }.text("message"))
    }

    private companion object {
        const val NUMBER = 7L
        val SMALL = byteArrayOf(9, 9)
    }
}
