package org.agentos.agent.home.rig

import android.widget.EditText
import io.github.colonelpanic8.freefall.skydive.SkydiveRejected
import org.agentos.agent.home.rig.RigActivity.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test

internal class KeyboardOperationsTest {
  @get:Rule val rig = TakuLiveRig()

  private val app get() = rig.activity

  private fun focus(field: () -> EditText): EditText {
    rig.show(Page.FIELDS)
    return field().also(::focusNext)
  }

  private fun focusNext(field: EditText) {
    rig.tap(rig.center(field))
    rig.until("${field.tag} to take the focus") { field.isFocused }
  }

  private fun assertText(expected: String, field: EditText) {
    val end = System.currentTimeMillis() + 3_000
    fun text() = rig.main { field.text.toString() }
    while (text() != expected && System.currentTimeMillis() < end) Thread.sleep(50)
    assertEquals(field.tag.toString(), expected, text())
  }

  private fun focusWeb(id: String) {
    rig.show(Page.WEB)
    rig.tap(rig.webCenter(id))
    assertWeb("document.activeElement.id", id)
  }

  private fun assertWeb(script: String, expected: String) {
    val end = System.currentTimeMillis() + 3_000
    while (rig.web(script) != expected && System.currentTimeMillis() < end) Thread.sleep(50)
    assertEquals(script, expected, rig.web(script))
  }

  @Test fun textOfAnyLanguageReachesEveryKindOfField() {
    val line = focus { app.line }
    rig.type("Hello 你好 😀")
    assertText("Hello 你好 😀", line)
    for ((field, text) in listOf(app.lines to "first\nsecond", app.password to "s3cret", app.number to "42", app.search to "咖啡")) {
      focusNext(field)
      rig.type(text)
      assertText(text, field)
    }
    rig.shot("after")
  }

  @Test fun typingContinuesAtTheCursor() {
    val line = focus { app.line }
    rig.type("ac")
    rig.press("left")
    rig.type("b")
    assertText("abc", line)
    rig.press("backspace")
    assertText("ac", line)
    rig.press("space")
    assertText("a c", line)
  }

  @Test fun enterStartsANewLineOrRunsTheFieldsAction() {
    val lines = focus { app.lines }
    rig.type("one")
    rig.press("enter")
    rig.type("two")
    assertText("one\ntwo", lines)
    focusNext(app.search)
    rig.type("tea")
    rig.press("enter")
    rig.until("the search action") { app.searches == listOf("tea") }
    assertText("tea", app.search)
    rig.shot("after")
  }

  @Test fun selectAllThenTypingReplacesTheText() {
    val line = focus { app.line }
    rig.type("old words")
    rig.selectAll()
    rig.until("everything to be selected") { line.selectionStart == 0 && line.selectionEnd == 9 }
    rig.shot("selected")
    rig.type("new")
    assertText("new", line)
  }

  @Test fun copyCutAndPasteMoveTextBetweenFields() {
    rig.clipboard = null
    val line = focus { app.line }
    rig.type("复制 me")
    rig.selectAll()
    rig.copy()
    rig.until("the clipboard") { app.getSystemService(android.content.ClipboardManager::class.java).hasPrimaryClip() }
    assertEquals("复制 me", rig.clipboard)
    assertText("复制 me", line)
    focusNext(app.search)
    rig.paste()
    assertText("复制 me", app.search)
    rig.selectAll()
    rig.cut()
    assertText("", app.search)
    focusNext(app.lines)
    rig.paste()
    rig.paste()
    assertText("复制 me复制 me", app.lines)
    rig.shot("after")
  }

  @Test fun undoBringsBackReplacedText() {
    val line = focus { app.line }
    rig.type("keep")
    assertText("keep", line)
    rig.selectAll()
    rig.press("backspace")
    assertText("", line)
    rig.undo()
    assertText("keep", line)
  }

  @Test fun shiftAndArrowsExtendTheSelection() {
    val line = focus { app.line }
    rig.type("abcd")
    rig.hotkey("shift", "left")
    rig.hotkey("shift", "left")
    rig.until("two characters to be selected") { line.selectionStart.coerceAtMost(line.selectionEnd) == 2 && line.hasSelection() }
    rig.type("X")
    assertText("abX", line)
  }

  @Test fun copyingAPasswordRevealsNothing() {
    rig.clipboard = "before"
    focus { app.password }
    rig.type("s3cret")
    assertText("s3cret", app.password)
    rig.selectAll()
    runCatching { rig.copy() }
    Thread.sleep(500)
    // Android copies the bullets it shows, so the clipboard does change.
    assertFalse("s3cret" in rig.clipboard.orEmpty())
  }

  @Test fun textReachesAWebPage() {
    focusWeb("line")
    rig.type("Hello 你好")
    assertWeb("document.getElementById('line').value", "Hello 你好")
    rig.selectAll()
    rig.type("again")
    assertWeb("document.getElementById('line').value", "again")
    rig.press("backspace")
    assertWeb("document.getElementById('line').value", "agai")
    rig.shot("after")
  }

  @Test fun webTextareasTakeNewLinesAndSearchFieldsSubmit() {
    focusWeb("area")
    rig.type("one")
    rig.press("enter")
    rig.type("two")
    assertWeb("document.getElementById('area').value", "one\ntwo")
    rig.tap(rig.webCenter("query"))
    assertWeb("document.activeElement.id", "query")
    rig.type("tea")
    rig.press("enter")
    assertWeb("events.includes('submit form')", "true")
    rig.shot("after")
  }

  @Test fun webPagesCopyCutAndPaste() {
    rig.clipboard = null
    focusWeb("line")
    rig.type("web words")
    assertWeb("document.getElementById('line').value", "web words")
    rig.selectAll()
    rig.cut()
    assertWeb("document.getElementById('line').value", "")
    assertEquals("web words", rig.clipboard)
    rig.paste()
    rig.paste()
    assertWeb("document.getElementById('line').value", "web wordsweb words")
    rig.shot("after")
  }

  @Test fun withoutAFocusedFieldNothingIsTyped() {
    assertThrows(SkydiveRejected::class.java) { rig.type("lost") }
  }
}
