package org.agentos.agent.live.local

import org.agentos.agent.live.auth.str
import org.agentos.agent.live.local.LocalAction.digits
import org.agentos.agent.live.local.LocalAction.named
import org.agentos.agent.live.local.Screens.outline
import org.agentos.agent.live.local.Screens.row
import org.agentos.agent.live.qwen.QwenAction
import org.agentos.agent.live.qwen.QwenTools
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalActionTest {
    private val tools = QwenTools(SkydiveDisplay(500, 1_000, 1_000, 2_000))
    private val screen = outline(row(0, "深色主题", on = false), row(1, "字体大小"))

    private fun read(answer: String) = LocalAction.read(answer, screen)

    private fun translated(answer: String) = read(answer)!!.let { tools.translate(it.name, it.arguments.toString()) }

    @Test fun everyAnswerIsAnActionThatTheOtherModelsKnow() {
        val answers =
            listOf(
                """{"action":"tap","x":500,"y":75}""",
                """{"action":"long_press","x":500,"y":75}""",
                """{"action":"swipe","direction":"up"}""",
                """{"action":"swipe","direction":"left"}""",
                """{"action":"type_text","text":"你好"}""",
                """{"action":"press_key","text":"back"}""",
                """{"action":"open_app","text":"微信"}""",
                """{"action":"circle","x":500,"y":75,"text":"深色主题"}""",
                """{"action":"say","text":"这是显示设置。"}""",
            )
        for (answer in answers) {
            val action = translated(answer)
            assertTrue("$answer: $action", action is QwenAction.Run)
        }
        assertEquals(QwenAction.Done, translated("""{"action":"done"}"""))
        assertTrue(translated("""{"action":"wait"}""") is QwenAction.Wait)
    }

    @Test fun aTapKnowsWhatItHits() {
        val tap = read("""{"action":"tap","x":500,"y":75}""")!!
        assertEquals("深色主题", tap.target?.name)
        assertEquals("深色主题", tap.arguments.str("text"))
        assertNull(read("""{"action":"tap","x":500,"y":900}""")!!.target)
    }

    @Test fun halfAnAnswerIsNone() {
        for (answer in listOf("", "点这里", """{"action":"tap","x":5""", """{"action":"tap","x":500}""", """{"x":1,"y":2}""", """{"action":"swipe","direction":"away"}""")) {
            assertNull(answer, read(answer))
        }
    }

    @Test fun aCircleGoesAroundTheControlAndNotOffTheScreen() {
        assertEquals("[0,50,1000,100]", read("""{"action":"circle","x":500,"y":900,"text":"深色主题"}""")!!.arguments["area"].toString())
        assertEquals("[0,0,70,35]", LocalAction.read("""{"action":"circle","x":10,"y":10,"text":"标志"}""", null)!!.arguments["area"].toString())
    }

    @Test fun aNameMayCarryASummaryAndSayWhatKindOfThingItIs() {
        val settings = outline(row(0, "显示 深色主题、字体大小、亮度"), row(1, "电池 100%"), row(2, "显示密度"))
        assertEquals("显示 深色主题、字体大小、亮度", settings.named("显示设置")?.name)
        assertEquals("电池 100%", settings.named("“电池”页面")?.name)
        assertNull(settings.named("亮度"))
        assertNull(settings.named("页面"))
    }

    @Test fun spokenNumbersBecomeDigits() {
        assertEquals("输入95588", "输入九五五八八".digits())
        assertEquals("拨打13800138000", "拨打幺三八零零幺三八零零零".digits())
        assertEquals("一二 stays, and so does 三点", "往下翻一二页，三点", "往下翻一二页，三点".digits())
    }
}
