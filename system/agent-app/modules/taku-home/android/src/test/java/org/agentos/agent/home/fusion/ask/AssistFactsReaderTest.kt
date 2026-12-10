// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-2 DoD: reading AssistStructure into facts — windows, WebView nodes, blocked pages, the 2048-node cap. */
class AssistFactsReaderTest {
  private class N(
    override val text: CharSequence? = null,
    override val visible: Boolean = true,
    override val focused: Boolean = false,
    override val inputType: Int = 0,
    override val className: String? = "android.widget.TextView",
    override val idEntry: String? = null,
    override val hint: CharSequence? = null,
    override val contentDescription: CharSequence? = null,
    override val htmlTag: String? = null,
    override val htmlType: String? = null,
    override val contentEditable: Boolean = false,
    override val assistBlocked: Boolean = false,
    val kids: List<AssistFactsReader.Node> = emptyList(),
  ) : AssistFactsReader.Node {
    override val childCount get() = kids.size
    override fun child(index: Int) = kids.getOrNull(index)
  }

  private class W(override val title: CharSequence?, override val root: AssistFactsReader.Node?) : AssistFactsReader.Window

  private val TEXT = 0x00000001          // InputType.TYPE_CLASS_TEXT
  private val PASSWORD = 0x00000081      // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD

  private fun chat() = N(className = "android.widget.FrameLayout", kids = listOf(
    N("周末局", idEntry = "action_bar_title"),
    N("周六晚上去鲤鱼门？我订了 6 人位"),
    N("可以。几点？我 7 点前到不了"),
    N("隐藏的草稿", visible = false, kids = listOf(N("子节点也不可见"))),
    N(null, focused = true, inputType = TEXT, className = "android.widget.EditText", idEntry = "input", hint = "发消息"),
  ))

  @Test fun aNativeChatPage() {
    val read = AssistFactsReader.read("微信", "com.tencent.mm", listOf(W("com.tencent.mm/com.tencent.mm.ui.LauncherUI", chat())))
    assertTrue(read.complete)
    val f = read.facts
    assertEquals("微信", f.appName)
    assertEquals("a component-name window title falls back to the toolbar title", "周末局", f.windowTitle)
    assertEquals("visible text only, in code points", "周末局".length + "周六晚上去鲤鱼门？我订了 6 人位".length + "可以。几点？我 7 点前到不了".length, f.visibleChars)
    assertFalse(f.assistBlocked)
    val e = assertNotNull(f.focusedEditable).let { f.focusedEditable!! }
    assertEquals("发消息", e.label)
    assertFalse(e.password)
    assertFalse(e.webEditor)
  }

  @Test fun severalWindowsAreSummedAndTheFirstTitleWins() {
    val read = AssistFactsReader.read("App", "com.app", listOf(W("报销单", N("一二三")), W("Toast", N("四五"))))
    assertEquals(5, read.facts.visibleChars)
    assertEquals("报销单", read.facts.windowTitle)
  }

  @Test fun webViewEditorsAndPasswords() {
    val page = N(className = "android.webkit.WebView", kids = listOf(
      N("文章标题"),
      N("secret", focused = false, htmlTag = "input", htmlType = "password"),
      N("草稿", focused = true, htmlTag = "div", contentEditable = true),
    ))
    val f = AssistFactsReader.read("浏览器", "com.android.chrome", listOf(W("文章标题 - Chrome", page))).facts
    assertEquals("a password's text is never counted", "文章标题".length + "草稿".length, f.visibleChars)
    assertTrue(f.focusedEditable!!.webEditor)
    val pw = AssistFactsReader.read("x", "x", listOf(W("t", N("hunter2", focused = true, inputType = PASSWORD, className = "android.widget.EditText")))).facts
    assertTrue(pw.focusedEditable!!.password)
    assertEquals(0, pw.visibleChars)
    val checkbox = N(focused = true, htmlTag = "input", htmlType = "checkbox", className = null)
    assertNull(AssistFactsReader.read("x", "x", listOf(W("t", checkbox))).facts.focusedEditable)
  }

  @Test fun aBlockedPage() {
    val f = AssistFactsReader.read("银行", "com.bank", listOf(W("Bank", N("余额", assistBlocked = true)))).facts
    assertTrue(f.assistBlocked)
    val nested = AssistFactsReader.read("x", "x", listOf(W("t", N(kids = listOf(N("a", assistBlocked = true)))))).facts
    assertTrue("a blocked view anywhere blocks the page", nested.assistBlocked)
  }

  @Test fun noStructureIsIncomplete() {
    val read = AssistFactsReader.read("微信", "com.tencent.mm", null)
    assertFalse(read.complete)
    assertEquals(0, read.facts.visibleChars)
    assertFalse(AssistFactsReader.read("x", "x", emptyList()).complete)
  }

  @Test fun aHugeStructureStopsAt2048Nodes() {
    val wide = N(kids = List(5_000) { N("字") })
    val read = AssistFactsReader.read("x", "x", listOf(W("t", wide)))
    assertFalse(read.complete)
    assertEquals(AssistFactsReader.NODE_LIMIT, read.nodes)
    assertTrue(read.facts.visibleChars < AssistFactsReader.NODE_LIMIT)
  }

  @Test fun aDeepStructureNeitherRecursesNorRunsForever() {
    var node: AssistFactsReader.Node = N("底")
    repeat(10_000) { node = N(kids = listOf(node)) }
    val read = AssistFactsReader.read("x", "x", listOf(W("t", node)))
    assertFalse("past the depth limit the read is incomplete", read.complete)
    assertTrue(read.nodes <= AssistFactsReader.DEPTH_LIMIT + 1)
  }

  @Test fun windowTitleRules() {
    assertEquals("周报", AssistFactsReader.windowTitle("周报", "com.x", null))
    assertEquals("", AssistFactsReader.windowTitle("com.x", "com.x", null))
    assertEquals("标题", AssistFactsReader.windowTitle("com.ss.android.lark.main.MainActivity", "com.ss.android.lark", "标题"))
    assertEquals("标题", AssistFactsReader.windowTitle(null, "com.x", "标题"))
  }
}
