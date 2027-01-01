package org.agentos.agent.live.qwen

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.agentos.agent.live.skydive.ScreenCommand
import org.agentos.agent.live.skydive.SkydiveCommands
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.agentos.agent.live.skydive.TaskRoute
import org.agentos.agent.live.skydive.SkydiveInk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class QwenToolsTest {
    private val display = SkydiveDisplay(500, 1_000, 1_000, 2_000)
    private val tools = QwenTools(display)

    private fun run(
        name: String,
        arguments: String,
        firstMark: Boolean = false,
    ) = tools.translate(name, arguments, firstMark) as QwenAction.Run

    private fun refusal(
        name: String,
        arguments: String,
    ) = (tools.translate(name, arguments) as QwenAction.Refused).reason

    /** What the phone would really do, through the parser that the agent uses. */
    private fun commands(
        name: String,
        arguments: String,
    ) = SkydiveCommands(display, localActions = true).let { parser -> run(name, arguments).commands.map(parser::parse) }

    private fun tapped(arguments: String) = (commands("tap", arguments).single() as ScreenCommand.Input).command.params.toString()

    @Test fun everyFormOfAPointThatTheModelReallySentHitsTheSameSpot() {
        val spot = """{"x":500,"y":460}"""
        for (arguments in listOf(
            """{"text":"a","point":[500,230]}""",
            """{"point":[[500,230]]}""",
            """{"point":{"x":500,"y":230}}""",
            """{"point":"[500, 230]"}""",
            """{"x":500,"y":230}""",
            """{"x":[500],"y":[230]}""",
            // The whole point in the first axis, and something in the second that is not its y.
            """{"x":[500,230],"y":[500,230]}""",
            """{"x":[500,230],"y":[230,500]}""",
            """{"x":[500,230],"y":[231]}""",
            // The box around the target, the way it learned to point.
            """{"point":[400,200,600,260]}""",
            """{"bbox":[400,200,600,260]}""",
            """{"area":[400,200,600,260]}""",
        )) assertEquals(arguments, spot, tapped(arguments))
    }

    @Test fun theEdgesStayOnTheScreen() {
        assertEquals("""{"x":998,"y":1998}""", tapped("""{"point":[1000,1000]}"""))
        assertEquals("""{"x":0,"y":0}""", tapped("""{"point":[0,0]}"""))
    }

    @Test fun aWrongPointIsExplainedAndNeverGuessed() {
        assertTrue(refusal("tap", """{"text":"a"}""").contains("point"))
        assertTrue(refusal("tap", """{"point":[500]}""").contains("两个数"))
        assertTrue(refusal("tap", """{"point":[500,1200]}""").contains("1000"))
        assertTrue(refusal("tap", """{"point":[500,-1]}""").contains("1000"))
        assertTrue(refusal("tap", """{"point":["left","top"]}""").contains("数字"))
        assertTrue("cut off", refusal("tap", """{"text": "推理强度选项""").contains("JSON"))
        assertTrue(refusal("fly", "{}").contains("fly"))
    }

    @Test fun touchesAndKeysBecomeTheAgentsOwnCommands() {
        assertEquals(listOf("Tap 2 times (500, 460)"), commands("double_tap", """{"point":[500,230]}""").map { (it as ScreenCommand.Input).detail })
        assertEquals("Long press", (commands("long_press", """{"point":[500,230]}""").single() as ScreenCommand.Input).detail)
        assertEquals("Drag", (commands("swipe", """{"point":[500,750],"to":[500,250]}""").single() as ScreenCommand.Input).detail)
        assertEquals("pinch", (commands("zoom_in", """{"point":[500,500]}""").single() as ScreenCommand.Input).kind)
        assertEquals("pinch", (commands("zoom_out", "{}").single() as ScreenCommand.Input).kind)
        for (key in listOf("back", "home", "enter", "backspace", "select_all", "copy", "cut", "paste", "undo")) {
            assertTrue(key, commands("press_key", """{"text":"$key"}""").single() is ScreenCommand.Input)
        }
        assertEquals(2, commands("type_text", """{"text":"你好","enter":true}""").size)
        assertEquals(1, commands("type_text", """{"text":"你好"}""").size)
        assertTrue(refusal("press_key", """{"text":"F13"}""").contains("back"))
        assertTrue(refusal("swipe", """{"point":[5,5],"to":[5,5]}""").isNotEmpty())
        assertEquals("from instead of point", "Drag", (commands("swipe", """{"from":[500,750],"to":[500,250]}""").single() as ScreenCommand.Input).detail)
    }

    @Test fun thePhonesOwnActionsTravelAsText() {
        assertEquals(ScreenCommand.Open("小红书"), commands("open_app", """{"text":"小红书"}""").single())
        assertEquals(ScreenCommand.Say("要发送吗？"), commands("say", """{"text":"要发送吗？"}""").single())
        assertEquals(ScreenCommand.Task("查一下\n明天的天气"), commands("run_task", """{"text":"查一下\n明天的天气"}""").single())
        assertEquals(ScreenCommand.Task("查机票", TaskRoute.SCREEN), commands("run_task", """{"text":"screen: 查机票"}""").single())
        assertEquals(ScreenCommand.Task("修一下构建", TaskRoute.CODEX), commands("run_task", """{"text":"codex：修一下构建"}""").single())
        assertTrue(commands("look", """{"point":[500,230]}""").single() is ScreenCommand.Look)
        assertEquals(ScreenCommand.Hangup, commands("hang_up", "").single())
        assertTrue(run("say", """{"text":"好"}""").ends)
        assertTrue(run("hang_up", "{}").ends)
        assertFalse(run("open_app", """{"text":"设置"}""").ends)
        assertEquals(QwenAction.Wait(1_500), tools.translate("wait", "{}"))
        assertEquals(QwenAction.Done, tools.translate("done", "{}"))
    }

    @Test fun wordsWithoutACallAreSpokenWithoutMarkup() {
        val parsed = SkydiveCommands(display, localActions = true).parse(tools.say("**今天**\n是星期四。"))
        assertEquals(ScreenCommand.Say("今天 是星期四。"), parsed)
    }

    @Test fun marksSurroundTheirTargetAndCarryTheirLabel() {
        val marks = commands("circle", """{"area":[400,200,600,260],"text":"在这里"}""").map { (it as ScreenCommand.Draw).ink as SkydiveInk.Mark }
        assertEquals(2, marks.size)
        val (circle, label) = marks
        assertTrue(circle.points.minOf { it.x } < 200 && circle.points.maxOf { it.x } > 300)
        assertTrue(circle.points.minOf { it.y } < 200 && circle.points.maxOf { it.y } > 260)
        assertEquals(circle.points.first(), circle.points.last())
        assertEquals("在这里", label.label)
        assertTrue("below the target", label.points.single().y > 260)
        assertEquals(5, (commands("box", """{"area":[600,260,400,200]}""").single() as ScreenCommand.Draw).let { (it.ink as SkydiveInk.Mark).points.size })
        assertEquals(2, (commands("underline", """{"area":[400,200,600,260]}""").single() as ScreenCommand.Draw).let { (it.ink as SkydiveInk.Mark).points.size })
        val low = commands("box", """{"area":[400,900,600,960],"text":"底部"}""").last() as ScreenCommand.Draw
        assertTrue("above a target at the bottom", (low.ink as SkydiveInk.Mark).points.single().y < 900)
        assertTrue(refusal("circle", "{}").contains("area"))
    }

    /** The line must not run through what it points at, however long and flat that is. */
    @Test fun aLoopPassesOutsideTheCornersOfItsTarget() {
        for (area in listOf(listOf(100, 300, 900, 340), listOf(400, 300, 500, 350), listOf(300, 200, 340, 800))) {
            val loop = ((commands("circle", """{"area":$area}""").single() as ScreenCommand.Draw).ink as SkydiveInk.Mark).points
            val (left, top, right, bottom) = area.mapIndexed { i, v -> if (i % 2 == 0) v * display.width / 1_000f else v * display.height / 1_000f }
            for (x in listOf(left, right)) for (y in listOf(top, bottom)) {
                val inside = loop.zipWithNext().count { (a, b) -> (a.y > y) != (b.y > y) && x < (b.x - a.x) * (y - a.y) / (b.y - a.y) + a.x } % 2 == 1
                assertTrue("$area $x,$y", inside)
            }
        }
    }

    @Test fun theFirstMarkReplacesTheOldOnes() {
        val first = run("box", """{"area":[1,1,9,9]}""", firstMark = true).commands
        assertEquals("computer.annotations.clear", first.first()["type"]!!.jsonPrimitive.content)
        assertEquals(1, run("box", """{"area":[1,1,9,9]}""").commands.size)
    }

    @Test fun everyOfferedActionIsExplainedAndUnderstood() {
        val function = QwenTools.DEFINITIONS.single().jsonObject["function"]!!.jsonObject
        assertEquals("phone", function["name"]!!.jsonPrimitive.content)
        val properties = function["parameters"]!!.jsonObject["properties"]!!.jsonObject
        val actions = properties["action"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(actions.size, actions.toSet().size)
        for (action in actions) {
            assertTrue(action, action in QwenTools.GUIDE)
            assertFalse(action, (tools.translate(action, "{}") as? QwenAction.Refused)?.reason.orEmpty().contains("没有 $action"))
        }
        // What the instructions talk about has to exist.
        val instructions = QwenPrompt.instructions(ZonedDateTime.now(), speech = true)
        assertTrue(QwenTools.GUIDE in instructions)
        for (word in Regex("\\b[a-z_]{3,}\\b").findAll(instructions).map { it.value }.toSet() - setOf("phone", "action", "true", "agent")) {
            val known = word in actions || word in properties || TaskRoute.of("$word: x").first != TaskRoute.PHONE
            assertTrue(word, known || tools.translate("press_key", """{"text":"$word"}""") is QwenAction.Run)
        }
    }

    @Test fun theActionIsFoundInTheCall() {
        assertEquals("tap", tools.action("phone", """{"action":"tap","point":[1,1]}"""))
        assertEquals("a function it made up", "say", tools.action("say", """{"text":"好"}"""))
        for (broken in listOf("{}", """{"action":""")) {
            assertEquals("phone", tools.action("phone", broken))
            assertTrue(tools.translate("phone", broken) is QwenAction.Refused)
        }
    }

    @Test fun anOutlineSaysWhatWasDoneButNotWhatWasTyped() {
        assertEquals("tap 加号", tools.outline("tap", """{"action":"tap","text":"加号","point":[1,1]}"""))
        assertEquals("open_app 小红书", tools.outline("open_app", """{"text":"小红书"}"""))
        assertEquals("type_text（6 个字）", tools.outline("type_text", """{"text":"s3cret"}"""))
        assertEquals("swipe向上", tools.outline("swipe", """{"point":[500,800],"to":[480,200]}"""))
        assertEquals("swipe向右", tools.outline("swipe", """{"point":[100,500],"to":[900,520]}"""))
        assertEquals("swipe", tools.outline("swipe", "{}"))
        assertEquals("look", tools.outline("look", """{"point":[500,800]}"""))
        assertEquals("cut off", "tap", tools.outline("tap", """{"text": "推"""))
    }
}
