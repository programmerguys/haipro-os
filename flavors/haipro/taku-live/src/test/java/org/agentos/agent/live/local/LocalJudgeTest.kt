package org.agentos.agent.live.local

import kotlinx.serialization.json.JsonObject
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.local.Screens.find
import org.agentos.agent.live.local.Screens.outline
import org.agentos.agent.live.local.Screens.question
import org.agentos.agent.live.local.Screens.row
import org.agentos.agent.live.qwen.QwenDialog
import org.agentos.agent.live.qwen.QwenTools
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalJudgeTest {
    private val tools = QwenTools(SkydiveDisplay(500, 1_000, 1_000, 2_000))
    private val apps = setOf("微信", "时钟")
    private val judge = LocalJudge(tools, isApp = { it in apps })

    private val display = outline(row(0, "深色主题", on = false), row(1, "字体大小"), row(2, "自动调节亮度", on = true))

    /** "tap 深色主题", or null when the model has to decide. */
    private fun shortcut(
        request: String,
        screen: ScreenOutline? = display,
        vararg steps: String,
    ) = judge.shortcut(judge.part(question(request, screen, *steps)))?.let(::told)

    private fun told(answer: JsonObject): String {
        val way = answer["point"]?.toString().orEmpty() + answer["to"]?.toString().orEmpty()
        return listOfNotNull(answer.str("action"), answer.str("text")?.ifEmpty { null } ?: way.ifEmpty { null }).joinToString(" ")
    }

    private fun check(
        written: String,
        request: String,
        screen: ScreenOutline? = display,
        vararg steps: String,
    ): String {
        val question = judge.part(question(request, screen, *steps))
        return told(judge.check(checkNotNull(LocalAction.read(written, screen)), question))
    }

    private val up = "swipe [500,720][500,300]"

    @Test fun workForTheBackgroundScreenOrCodexIsPassedOnWhole() {
        for (request in listOf("去后台屏打开携程，然后查明天去东京的机票", "让 Codex 修一下登录崩溃，然后跑测试")) {
            assertEquals("run_task $request", shortcut(request))
            assertEquals("done", shortcut(request, display, "run_task $request"))
        }
    }

    @Test fun whatLeavesNothingToThinkAboutIsDoneAtOnce() {
        val orders =
            mapOf(
                "返回" to "press_key back",
                "请返回上一页。" to "press_key back",
                "回到桌面吧" to "press_key home",
                "往下滑一下" to up,
                "往下翻一页" to up,
                "往上翻" to "swipe [500,300][500,720]",
                "打开微信" to "open_app 微信",
                "打开字体大小" to "tap 字体大小",
                "点一下“字体大小”" to "tap 字体大小",
                "进入字体大小页面" to "tap 字体大小",
                "打开深色主题" to "tap 深色主题",
                "把深色主题打开" to "tap 深色主题",
                "关掉自动调节亮度" to "tap 自动调节亮度",
                "找到字体大小" to "circle 字体大小",
            )
        for ((order, action) in orders) assertEquals(order, action, shortcut(order))
    }

    @Test fun anAppThatTheModelOpenedIsOpen() {
        assertNull("the names of the apps are not known yet", shortcut("打开设置"))
        assertEquals("done", shortcut("打开设置", display, "open_app 设置"))
        assertNull("it did not open", shortcut("打开设置", display, "open_app 设置" + QwenDialog.FAILED))
        assertNull("that was another one", shortcut("打开设置", display, "open_app 时钟"))
    }

    @Test fun whatNeedsThoughtIsLeftToTheModel() {
        for (order in listOf("这是什么页面？", "往上滑", "打开电池", "把字调大一点", "点第二个", "关掉字体大小", "输入你好", "给妈妈发消息")) {
            assertNull(order, shortcut(order))
        }
        assertNull("no list of the controls", shortcut("打开字体大小", screen = null))
        assertEquals("needs no list", "press_key back", shortcut("返回", screen = null))
    }

    @Test fun twoControlsOfOneNameAreNotGuessed() {
        assertNull(shortcut("点收藏", outline(row(0, "收藏"), row(1, "收藏"))))
    }

    @Test fun aSwitchIsNotTurnedTheWrongWay() {
        assertEquals("say “自动调节亮度”已经是开着的。", shortcut("打开自动调节亮度"))
        assertEquals("say “深色主题”已经是关着的。", shortcut("把深色主题关掉"))
    }

    @Test fun onePressEndsTheOrder() {
        assertEquals("press_key back", shortcut("返回"))
        assertEquals("done", shortcut("返回", display, "press_key back"))
        assertEquals("tap 字体大小", shortcut("打开字体大小"))
        assertNull("nothing happened, the model shall look", shortcut("打开字体大小", display, "tap 字体大小${QwenDialog.UNMOVED}"))
    }

    @Test fun whatTheFenceRefusedIsTriedAgain() {
        val failed = "tap 字体大小${QwenDialog.FAILED}"
        shortcut("打开字体大小")
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, failed))
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, failed, failed))
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, failed, failed, failed))
        assertNull(shortcut("打开字体大小", display, failed, failed, failed, failed))
    }

    @Test fun toTheEndOfThePageMeansUntilNothingMoves() {
        val down = "swipe [500,300][500,720]"
        for (order in listOf("翻到最下面", "一直往下滑到底", "滚动到页面底部", "帮我拉到最底部")) assertEquals(order, up, shortcut(order))
        for (order in listOf("翻到最上面", "滑到顶", "滚到顶部")) assertEquals(order, down, shortcut(order))
        assertEquals(up, shortcut("翻到最下面", display, up, up, up, up, up))
        assertEquals("done", shortcut("翻到最下面", display, up, up + QwenDialog.UNMOVED))
        assertEquals("done", shortcut("翻到最下面", display, *Array(10) { up }))
    }

    @Test fun aButtonThatBecameItsOppositeIsNotPressedAgain() {
        val idle = outline(row(0, "闹钟"), row(1, "秒表"), row(2, "开始"))
        val running = outline(row(0, "闹钟"), row(1, "秒表"), row(2, "暂停"), row(3, "计圈"))
        val pause = """{"action":"tap","x":500,"y":175}"""

        judge.remember(LocalAction.tap(idle.find("开始"), idle), idle)
        assertEquals("done", check(pause, "开始计时", running, "tap 开始"))
        assertEquals("the user asked for it", "tap 暂停", check(pause, "开始计时，过一会儿暂停", running, "tap 开始"))
        assertEquals("nothing had happened", "tap 暂停", check(pause, "开始计时", running, "tap 开始${QwenDialog.UNMOVED}"))
        // The next page has something else in the same place.
        val page = outline(row(0, "铃声"), row(1, "重复"), row(2, "暂停"))
        assertEquals("tap 暂停", check(pause, "开始计时", page, "tap 开始"))
    }

    @Test fun aSearchIsThreeSteps() {
        val closed = outline(row(0, "搜索设置"), row(1, "电池"))
        val open = outline(row(0, "搜索", field = true, focused = true))
        for (order in listOf("搜索 存储", "搜一下存储", "搜存储")) {
            assertEquals("tap 搜索设置", shortcut(order, closed))
            assertEquals("type_text 存储", shortcut(order, open, "tap 搜索设置"))
            assertEquals("press_key enter", shortcut(order, open, "tap 搜索设置", "type_text（2 个字）"))
            assertEquals("done", shortcut(order, open, "tap 搜索设置", "type_text（2 个字）", "press_key enter"))
        }
        assertNull("perhaps in another app", shortcut("在淘宝里搜索耳机", closed))
        assertNull("no field came up", shortcut("搜存储", closed).let { shortcut("搜存储", closed, "tap 搜索设置") })
    }

    @Test fun aRowMayTellWhatIsBehindIt() {
        val settings = outline(row(0, "显示 深色主题、字体大小、亮度"), row(1, "电池 100%"))
        assertEquals("tap 显示 深色主题、字体大小、亮度", shortcut("打开字体大小", settings))
        assertEquals("tap 字体大小", shortcut("打开字体大小", display, "tap 显示 深色主题、字体大小、亮度"))
        assertEquals("done", shortcut("打开字体大小", display, "tap 显示 深色主题、字体大小、亮度", "tap 字体大小"))
        assertEquals("tap 显示 深色主题、字体大小、亮度", shortcut("打开字体大小", settings))
        assertNull("one such step is enough", shortcut("打开字体大小", settings, "tap 显示 深色主题、字体大小、亮度"))
    }

    @Test fun howASwitchStandsIsReadAndNotGuessed() {
        for (question in listOf("深色主题现在开着吗", "深色主题开了吗？", "深色主题是开着的吗", "深色主题关了没有")) {
            assertEquals(question, "say “深色主题”现在是关着的。", shortcut(question))
        }
        assertEquals("say “自动调节亮度”现在是开着的。", shortcut("自动调节亮度打开了吗"))
        assertNull("no switch", shortcut("字体大小开着吗"))
    }

    @Test fun thePageThatIsOpenNeedsNoTap() {
        val titled = outline(row(0, "显示", words = true), row(1, "深色主题", on = false))
        assertEquals("done", shortcut("打开显示设置", titled))
        // The words further down are only words.
        assertNull(shortcut("打开显示设置", outline(row(0, "返回按钮"), row(8, "显示", words = true))))
    }

    @Test fun aLongRequestGoesOneStepAtATime() {
        val both = "打开字体大小，然后把深色主题打开"
        val first = judge.part(question(both, display))
        assertEquals("打开字体大小", first.request)
        assertEquals("tap 字体大小", told(judge.shortcut(first)!!))
        val after = question(both, display, "tap 字体大小")
        val done = judge.shortcut(judge.part(after))!!
        assertEquals("done", told(done))
        assertTrue(judge.goesOn(done, after))
        val second = judge.part(after)
        assertEquals("把深色主题打开", second.request)
        assertEquals("打开字体大小", second.earlier)
        assertEquals(emptyList<String>(), second.steps)
        assertEquals("tap 深色主题", told(judge.shortcut(second)!!))
        val end = question(both, display, "tap 字体大小", "tap 深色主题")
        assertFalse(judge.goesOn(judge.shortcut(judge.part(end))!!, end))
    }

    @Test fun aPartThatIsTrueAlreadyTakesNoStep() {
        val titled = outline(row(0, "显示", words = true), row(1, "深色主题", on = false))
        val both = question("打开显示设置，然后打开深色主题", titled)
        val done = judge.shortcut(judge.part(both))!!
        assertEquals("done", told(done))
        assertTrue(judge.goesOn(done, both))
        assertEquals("tap 深色主题", told(judge.shortcut(judge.part(both))!!))
    }

    @Test fun whatIsToBeWrittenIsNotTakenApart() {
        val message = "给妈妈发消息说先吃饭，然后打开电视"
        assertEquals(message, judge.part(question(message)).request)
    }

    @Test fun itMeansWhatWasTouchedLast() {
        judge.remember(judge.shortcut(judge.part(question("打开深色主题", display)))!!, display)
        val on = outline(row(0, "深色主题", on = true), row(1, "字体大小"))
        assertEquals("tap 深色主题", shortcut("再关掉它", on))
        judge.remember(judge.shortcut(judge.part(question("找到字体大小", on)))!!, on)
        assertEquals("tap 字体大小", shortcut("点进去", on))
    }

    @Test fun typingNeedsACursor() {
        val empty = outline(row(0, "搜索设置"), row(1, "电池"))
        val ready = outline(row(0, "搜索", field = true, focused = true))
        assertEquals("type_text 95588", shortcut("输入 95588", ready))
        assertNull(shortcut("输入 95588", empty))
        assertEquals("tap 搜索设置", check("""{"action":"type_text","text":"字体"}""", "在设置里搜索 字体", empty))
        assertEquals("type_text 字体", check("""{"action":"type_text","text":"字体"}""", "在设置里搜索 字体", ready))
    }

    @Test fun talkInsteadOfActionBecomesALookFurtherDown() {
        val say = """{"action":"say","text":"我没有找到电池"}"""
        assertEquals(up, check(say, "打开电池"))
        assertEquals("at the end of the page it may say so", "say 我没有找到电池", check(say, "打开电池", display, "swipe向上${QwenDialog.UNMOVED}"))
        assertEquals("a question", "say 我没有找到电池", check(say, "电池还剩多少？"))
        assertEquals(up, check("""{"action":"tap","x":500,"y":75}""", "打开电池", outline(row(0, "搜索设置"), row(1, "蓝牙"))))
    }

    @Test fun anAppThatNobodySpokeOfIsNotOpened() {
        assertEquals(up, check("""{"action":"open_app","text":"设置"}""", "进入电池页面"))
        assertEquals("open_app 设置", check("""{"action":"open_app","text":"设置"}""", "进入设置里的电池页面"))
        assertEquals("open_app 设置", check("""{"action":"open_app","text":"设置"}""", "我想调亮度"))
    }

    @Test fun theQuestionIsNoAnswer() {
        assertEquals("say 这个我看不出来。", check("""{"action":"say","text":"闹钟音量是多少？"}""", "闹钟音量是多少"))
        assertEquals("an order it only repeats", up, check("""{"action":"say","text":"打开‘关于手机’。"}""", "打开“关于手机”"))
    }

    @Test fun aMarkGoesWhereTheNameIs() {
        assertEquals("circle 字体大小", check("""{"action":"circle","x":500,"y":75,"text":"字体大小"}""", "圈出字体大小"))
        val circle = """{"action":"circle","x":500,"y":75,"text":"电池"}"""
        assertEquals("nothing here is called that", up, check(circle, "圈出电池"))
        assertEquals("say 这一页上没有找到“电池”。", check(circle, "圈出电池", display, "swipe向上${QwenDialog.UNMOVED}"))
        assertEquals("the apps say nothing about this screen", "circle 电池", check(circle, "圈出电池", null))
    }

    @Test fun itDoesNotGoOnAfterItIsDone() {
        val back = """{"action":"press_key","text":"back"}"""
        assertEquals("press_key back", check(back, "退两层看看"))
        assertEquals("done", check(back, "我想退出去", display, "press_key back"))
        assertEquals("press_key back", check(back, "往回退两次", display, "press_key back"))
        assertEquals("done", check(back, "往回退两次", display, "press_key back", "press_key back"))
        val swipe = """{"action":"swipe","direction":"up"}"""
        assertEquals(up, check(swipe, "一直往下翻到底", display, "swipe向上", "swipe向上"))
        assertEquals("done", check(swipe, "一直往下翻到底", display, "swipe向上", "swipe向上${QwenDialog.UNMOVED}"))
        assertEquals("say 已经到头了，没有找到。", check(swipe, "有没有电池", display, "swipe向上", "swipe向上${QwenDialog.UNMOVED}"))
        val tap = """{"action":"tap","x":500,"y":75}"""
        assertEquals("a switch would go back", "done", check(tap, "我要护眼", display, "tap 深色主题"))
    }

    @Test fun nextMayBePressedAgain() {
        val pages = outline(row(0, "下一步"), row(1, "跳过"))
        assertEquals("tap 下一步", check("""{"action":"tap","x":500,"y":75}""", "帮我走完这个向导", pages, "tap 下一步"))
    }

    @Test fun lookingForSomethingEnds() {
        val swipe = """{"action":"swipe","direction":"up"}"""
        val steps = Array(10) { "swipe向上" }
        assertEquals(up, check(swipe, "有没有电池", display, *steps.drop(1).toTypedArray()))
        assertTrue(check(swipe, "有没有电池", display, *steps).startsWith("say 找了很久"))
        assertEquals(up, check(swipe, "一直往下翻", display, *steps))
    }

    @Test fun goingInCirclesEnds() {
        val steps = (1..4).flatMap { listOf("tap 深色主题", "press_key back") }.toTypedArray()
        assertTrue(check("""{"action":"tap","x":500,"y":75}""", "帮我护眼", display, *steps).startsWith("say 我在同样的几步"))
    }

    @Test fun whatCannotBeTakenBackIsAskedFirst() {
        val mail = outline(row(0, "发送"), row(1, "删除邮件"), row(2, "归档"))
        val second = """{"action":"tap","x":500,"y":125}"""
        assertTrue(check(second, "处理一下这封邮件", mail).startsWith("say 要点“删除邮件”吗？"))
        assertEquals("tap 删除邮件", check(second, "把这封邮件删掉", mail))
        assertTrue(check("""{"action":"tap","x":500,"y":75}""", "看看这封邮件", mail).startsWith("say 要点“发送”吗？"))
    }

    @Test fun theLogTellsWhoDecided() {
        assertEquals("phone", judge.shortcut(judge.part(question("返回", display)))!!.str("by"))
        val question = judge.part(question("打开电池", display))
        val better = judge.check(LocalAction.read("""{"action":"say","text":"没有"}""", display)!!, question)
        assertEquals("say 没有", better.str("instead_of"))
        assertNull(judge.check(LocalAction.read("""{"action":"wait"}""", display)!!, question).str("instead_of"))
    }

    @Test fun spokenWordsAreMendedAndTypedOnesAreNot() {
        val asked = mutableListOf<List<String>>()
        val judge =
            LocalJudge(tools, isApp = { false }) { heard, names ->
                asked += names
                heard.replace("自体", "字体")
            }
        assertEquals("打开自体大小", judge.part(question("打开自体大小", display)).request)
        assertTrue(asked.isEmpty())
        assertEquals("打开字体大小", judge.part(question("打开自体大小", display), spoken = true).request)
        assertTrue("字体大小" in asked.first())
        assertEquals("what is to be written stays", "输入自体", judge.part(question("输入自体", display), spoken = true).request)
    }

}
