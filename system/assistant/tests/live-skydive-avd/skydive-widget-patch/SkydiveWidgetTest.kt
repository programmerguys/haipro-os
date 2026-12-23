package org.agentos.agent.live.skydive

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveWidgetTest {
    private val display = SkydiveDisplay(width = 720, height = 1616, screenWidth = 1080, screenHeight = 2424)

    @Test
    fun parsesJsonWithPixelCoordinates() {
        val spec =
            SkydiveWidgetParser.parse(
                """{"label":"咖啡配比","x":360,"y":808,"request":"手冲咖啡 10-30g 粉水比计算器","start":18}""",
                display,
            )
        assertEquals("咖啡配比", spec.label)
        assertEquals(0.5, spec.x, 0.001)
        assertEquals(0.5, spec.y, 0.001)
        assertEquals(18, spec.start)
        assertTrue(spec.actionViews)
        assertEquals("#171717", spec.bg)
        assertEquals("#FFFFFF", spec.fg)
        assertEquals("pill", spec.shape)
    }

    @Test
    fun parsesJsonAliasesAndNormalizedCoordinates() {
        val spec =
            SkydiveWidgetParser.parse(
                """{"title":"K线做空","x":0.25,"y":0.95,"prompt":"做空回补价盈亏计算"}""",
                display,
            )
        assertEquals("K线做空", spec.label)
        assertEquals(0.25, spec.x, 0.001)
        assertEquals(0.86, spec.y, 0.001)
        assertFalse(spec.actionViews)
    }

    @Test
    fun parsesShorthandPipeFormat() {
        val spec = SkydiveWidgetParser.parse("540,404 笔记估算 | 根据点赞数估算互动率", display)
        assertEquals("笔记估算", spec.label)
        assertEquals(0.75, spec.x, 0.001)
        assertEquals(0.25, spec.y, 0.001)
        assertEquals("根据点赞数估算互动率", spec.request)
    }

    @Test
    fun commandsInterceptsWidgetTextAndDirectType() {
        val commands = SkydiveCommands(display, localActions = true)
        val fromText =
            buildJsonObject {
                put("type", "computer.text")
                put("text", """@taku widget {"label":"调色","x":360,"y":500,"request":"对比滤镜参数"}""")
            }
        val parsedText = commands.parse(fromText) as ScreenCommand.Widget
        assertEquals("调色", parsedText.spec.label)
        assertTrue(commands.isWidget(fromText))

        val direct: JsonObject =
            buildJsonObject {
                put("type", "place_widget")
                put("label", "预算")
                put("x", JsonPrimitive(0.6))
                put("y", JsonPrimitive(0.3))
                put("request", "旅行预算分配")
            }
        val parsedDirect = commands.parse(direct) as ScreenCommand.Widget
        assertEquals("预算", parsedDirect.spec.label)
        assertTrue(commands.isWidget(direct))
    }

    @Test
    fun promptMentionsWidgetCommand() {
        val prompt = SkydivePrompts.context(display, SkydiveSignaling.Replies.OVERLAY, SkydiveAbilities(localActions = true, speech = true))
        assertTrue(prompt.contains("@taku widget"))
        assertTrue(prompt.contains("@taku clear_widget"))
        assertTrue(prompt.contains("工具卡"))
        assertTrue(prompt.contains("画板"))
        assertTrue(prompt.contains("计算器"))
        assertTrue(prompt.contains("对比器"))
        assertTrue(prompt.contains("计时器"))
        assertFalse(prompt.contains("看不到屏幕"))
        assertTrue(prompt.contains("下游卡片引擎会直接看到当前屏幕截图"))
        assertTrue(prompt.contains("用户意图与核心任务"))
        assertTrue(prompt.contains("交互形态与控件逻辑"))
        assertTrue(prompt.contains("需要重点读取/聚焦的屏幕要素"))
        assertTrue(prompt.contains("建议裁剪贴入的屏幕实物图"))
        assertTrue(prompt.contains("data-slot/data-query"))
        assertTrue(prompt.contains("无需裁图"))
        assertTrue(prompt.contains("y < 0.08"))
        assertTrue(prompt.contains("y > 0.88"))
        assertEquals(1, Regex("@taku widget \\{").findAll(prompt).count())
        assertTrue(prompt.contains("@taku update_widget"))
        assertTrue(prompt.contains("原地热更新"))
        assertTrue(prompt.contains("不要先 clear_widget 再重放胶囊"))
        assertTrue(prompt.contains("无论是否已点开"))
        assertEquals(1, Regex("@taku update_widget \\{").findAll(prompt).count())
    }

    @Test
    fun parsesUpdateWidgetJsonAndPlainTextAndInterceptsCommand() {
        val jsonSpec = SkydiveWidgetUpdateParser.parse("""{"target":"咖啡配比","request":"把粉水比滑杆范围改成1:10到1:20"}""")
        assertEquals("咖啡配比", jsonSpec.target)
        assertEquals("把粉水比滑杆范围改成1:10到1:20", jsonSpec.request)

        val aliasSpec = SkydiveWidgetUpdateParser.parse("""{"cardId":"pin-abc123","instruction":"字体放大并加清空按钮"}""")
        assertEquals("pin-abc123", aliasSpec.target)
        assertEquals("字体放大并加清空按钮", aliasSpec.request)

        val blankTarget = SkydiveWidgetUpdateParser.parse("""{"target":"   ","change":"深色按钮改为橙色"}""")
        assertEquals(null, blankTarget.target)
        assertEquals("深色按钮改为橙色", blankTarget.request)

        val plainSpec = SkydiveWidgetUpdateParser.parse("把字体放大一点并加个按热量排序按钮")
        assertEquals(null, plainSpec.target)
        assertEquals("把字体放大一点并加个按热量排序按钮", plainSpec.request)

        val emptyErr = runCatching { SkydiveWidgetUpdateParser.parse("   ") }
        assertTrue(emptyErr.isFailure)

        val commands = SkydiveCommands(display, localActions = true)
        val fromJsonText =
            buildJsonObject {
                put("type", "computer.text")
                put("text", """@taku update_widget {"target":"番茄钟","request":"加静音开关"}""")
            }
        val parsedJsonText = commands.parse(fromJsonText) as ScreenCommand.UpdateWidget
        assertEquals("番茄钟", parsedJsonText.spec.target)
        assertEquals("加静音开关", parsedJsonText.spec.request)
        assertTrue(commands.isWidget(fromJsonText))

        val fromPlainText =
            buildJsonObject {
                put("type", "computer.text")
                put("text", "@taku update_widget 把字体放大一点并加个按热量排序按钮")
            }
        val parsedPlainText = commands.parse(fromPlainText) as ScreenCommand.UpdateWidget
        assertEquals(null, parsedPlainText.spec.target)
        assertEquals("把字体放大一点并加个按热量排序按钮", parsedPlainText.spec.request)
        assertTrue(commands.isWidget(fromPlainText))

        val directUpdate =
            buildJsonObject {
                put("type", "update_widget")
                put("target", "营养对比")
                put("request", "按蛋白质降序排列")
            }
        val parsedDirect = commands.parse(directUpdate) as ScreenCommand.UpdateWidget
        assertEquals("营养对比", parsedDirect.spec.target)
        assertEquals("按蛋白质降序排列", parsedDirect.spec.request)
        assertTrue(commands.isWidget(directUpdate))
    }
}
