package org.agentos.agent.live.control

import org.agentos.agent.live.control.ScreenOutline.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shapes of these trees are those of Settings, Clock and a web page on a Pixel 9. */
class ScreenOutlineTest {
    private fun box(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) = ScreenBox(left, top, right, bottom)

    private fun group(
        box: ScreenBox,
        vararg children: UiNode,
    ) = UiNode(box, children = children.toList())

    private fun words(
        box: ScreenBox,
        text: String,
    ) = UiNode(box, text = text)

    private fun button(
        box: ScreenBox,
        text: String,
    ) = UiNode(box, text = text, clickable = true)

    /** A row of Settings: the row itself takes the touch, the words and the switch in it only show. */
    private fun setting(
        top: Int,
        title: String,
        summary: String? = null,
        on: Boolean? = null,
    ) = UiNode(
        box(0, top, 1_000, top + 100),
        clickable = true,
        children =
            listOfNotNull(
                group(
                    box(40, top, 700, top + 100),
                    group(box(40, top + 10, 700, top + 90), words(box(40, top + 10, 400, top + 50), title), words(box(40, top + 50, 400, top + 90), summary.orEmpty())),
                ),
                on?.let { UiNode(box(850, top + 20, 950, top + 80), id = "switch_widget", checkable = true, checked = it) },
            ),
    )

    private fun screen(vararg children: UiNode) = ScreenOutline.of(listOf(group(box(0, 0, 1_000, 2_000), *children)), 1_000, 2_000)

    @Test fun containersAreGoneAndARowIsNamedAfterWhatItHolds() {
        val outline = screen(group(box(0, 0, 1_000, 2_000), group(box(0, 200, 1_000, 400), setting(200, "WLAN", "已连接", on = true), setting(300, "蓝牙", on = false))))
        assertEquals(
            listOf(
                ScreenOutline.Element(Kind.SWITCH, "WLAN 已连接", "开", box(0, 200, 1_000, 300), ""),
                ScreenOutline.Element(Kind.SWITCH, "蓝牙", "关", box(0, 300, 1_000, 400), ""),
            ),
            outline.elements,
        )
        assertEquals("WLAN 已连接[开] 500,125\n蓝牙[关] 500,175", outline.list())
        assertEquals("in the pixels of another picture", "WLAN 已连接[开] 200,100\n蓝牙[关] 200,140", outline.list(400, 800))
    }

    @Test fun aSwitchThatTakesItsOwnTouchStaysNextToItsRow() {
        val row = UiNode(box(0, 100, 1_000, 200), clickable = true, children = listOf(words(box(40, 110, 400, 190), "深色主题"), UiNode(box(850, 110, 950, 190), description = "深色主题", clickable = true, checkable = true)))
        assertEquals("深色主题 500,75 | 深色主题[关] 900,75", screen(row).list())
    }

    @Test fun whatIsOutsideOfItsListOrBehindAnotherWindowIsNotThere() {
        val list = group(box(0, 200, 1_000, 600), button(box(0, 500, 1_000, 600), "显示"), button(box(0, 598, 1_000, 700), "只露出一条线"), button(box(0, 700, 1_000, 800), "下面"))
        val page = group(box(0, 0, 1_000, 2_000), list, button(box(0, 1_500, 1_000, 1_600), "被键盘挡住"), button(box(0, 1_000, 1_000, 1_100), "被弹窗挡住"))
        val dialog = group(box(100, 900, 900, 1_200), button(box(600, 1_110, 880, 1_190), "确定"))
        val keyboard = UiNode(box(0, 1_400, 1_000, 2_000))
        val outline = ScreenOutline.of(listOf(keyboard, dialog, page), 1_000, 2_000)
        assertEquals(listOf("显示", "确定"), outline.controls.map { it.name })
    }

    @Test fun fieldsShowWhatBelongsInThemAndWhatIsInThemButNeverAPassword() {
        val outline =
            screen(
                UiNode(box(0, 100, 1_000, 200), text = "小林", hint = "姓名", clickable = true, editable = true, focused = true),
                UiNode(box(0, 300, 1_000, 400), text = "hunter2", description = "密码", clickable = true, editable = true, password = true),
                UiNode(box(0, 500, 1_000, 600), text = "hunter2", password = true),
            )
        assertEquals("姓名[输入框，有光标，内容：小林] 500,75\n密码[输入框，密码] 500,175", outline.list())
        assertFalse(outline.elements.any { "hunter2" in it.toString() })
    }

    @Test fun aSliderTellsWhereItBeginsAndEnds() {
        val row = group(box(0, 100, 1_000, 300), words(box(0, 100, 300, 150), "音量"), UiNode(box(100, 200, 900, 260), description = "媒体音量", slider = 30))
        assertEquals("媒体音量[滑块 30%] 从100,115到900,115", screen(row).list())
    }

    @Test fun tenEqualButtonsAreToldApartByTheirRow() {
        val rows = (1..9).map { group(box(0, it * 100, 1_000, it * 100 + 80), words(box(0, it * 100, 200, it * 100 + 80), "文件$it"), button(box(300, it * 100, 500, it * 100 + 80), "删除"), words(box(310, it * 100, 490, it * 100 + 80), "删除")) }
        assertEquals("文件5 | 删除 400,270", screen(*rows.toTypedArray()).list().lines()[4])
    }

    @Test fun anIconWithoutANameIsListedByWhatItsDevelopersCallItAndABareAreaIsNot() {
        val icon = UiNode(box(900, 100, 960, 160), id = "btn_more", clickable = true)
        val area = UiNode(box(0, 200, 1_000, 1_800), id = "content", clickable = true, children = listOf(button(box(0, 300, 500, 400), "按钮")))
        assertEquals("btn more 930,65\n按钮 250,175", screen(icon, area).list())
    }

    @Test fun aScreenThatSaysLittleIsNotRichAndOneWithAnArticleIsNotComplete() {
        val buttons = (1..4).map { button(box(0, it * 100, 1_000, it * 100 + 80), "第 $it 个") }
        assertFalse("a game", screen(buttons[0]).rich)
        assertTrue(screen(*buttons.toTypedArray()).rich)
        val dialog = screen(*buttons.toTypedArray(), words(box(0, 600, 1_000, 700), "要保存吗？"))
        assertTrue(dialog.complete)
        assertEquals("要保存吗？", dialog.list().lines().last())
        val article = screen(*buttons.toTypedArray(), *(1..9).map { words(box(0, 600 + it * 100, 1_000, 690 + it * 100), "第 $it 段，" + "字".repeat(40)) }.toTypedArray())
        assertTrue(article.rich)
        assertFalse("has to be read in the picture", article.complete)
        assertEquals(4, article.list().lines().size)
        val endless = screen(*(1..70).map { button(box(0, it * 25, 1_000, it * 25 + 24), "第 $it 个") }.toTypedArray())
        assertFalse(endless.complete)
        assertEquals("（下面还有）", endless.list().lines().last())
    }

    private fun settings(
        wifi: Boolean = true,
        battery: String = "80%",
        shift: Int = 0,
    ) = screen(setting(200 + shift, "WLAN", on = wifi), setting(400 + shift, "蓝牙", on = false), setting(600 + shift, "电池", battery), setting(800 + shift, "显示"))

    @Test fun onlyTheDifferenceIsTold() {
        assertTrue(settings().changesSince(settings()).none)
        val flipped = settings(wifi = false).changesSince(settings())
        assertEquals(listOf("WLAN：“开”变成“关”"), flipped.lines)
        assertEquals("where to look", listOf(box(0, 200, 1_000, 300)), flipped.boxes.distinct())
        assertEquals(listOf("“电池 80%”变成“电池 79%”"), settings(battery = "79%").changesSince(settings()).lines)
        assertEquals(listOf("4 处移动了位置"), settings(shift = 50).changesSince(settings()).lines)
    }

    @Test fun whatAppearsAndGoesIsNamed() {
        val before = settings()
        val after = ScreenOutline.of(listOf(group(box(100, 1_000, 900, 1_300), button(box(600, 1_200, 880, 1_280), "断开")), group(box(0, 0, 1_000, 2_000), setting(200, "WLAN", on = true), setting(400, "蓝牙", on = false), setting(600, "电池", "80%"), setting(800, "显示"))), 1_000, 2_000)
        assertEquals(listOf("出现了“断开”"), after.changesSince(before).lines)
        assertEquals(listOf("没有了“断开”"), before.changesSince(after).lines)
    }

    @Test fun anotherPageIsNotADifference() {
        val before = screen(*(1..8).map { setting(it * 100, "第 $it 项") }.toTypedArray())
        val after = screen(*(1..8).map { setting(it * 100, "别的 ${'a' + it}") }.toTypedArray()).changesSince(before)
        assertTrue(after.otherPage)
        assertTrue(after.lines.isEmpty())
        assertFalse(after.none)
    }

    @Test fun aTouchMeetsTheSameThingOnlyInTheSameRow() {
        fun files(first: Int) = screen(*(0..5).map { group(box(0, 100 + it * 100, 1_000, 200 + it * 100), words(box(0, 110 + it * 100, 300, 190 + it * 100), "图" + ('a' + first + it)), button(box(800, 110 + it * 100, 950, 190 + it * 100), "删除")) }.toTypedArray())
        val delete = ScreenPoint(875, 350)
        assertTrue(files(0).still(delete, files(0)))
        assertFalse("the list moved by one row, and the button there deletes another picture", files(1).still(delete, files(0)))
        assertTrue("a download that goes on", settings(battery = "79%").still(ScreenPoint(500, 650), settings()))
        assertFalse("unless something is known to have moved", settings(battery = "79%").still(ScreenPoint(500, 650), settings(), exactly = true))
        assertFalse(settings(shift = 100).still(ScreenPoint(500, 450), settings()))
        assertNull(settings().at(ScreenPoint(500, 1_900)))
    }
}
