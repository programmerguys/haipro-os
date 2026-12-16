package org.agentos.agent.home.rig

import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import io.github.colonelpanic8.freefall.skydive.SkydiveRejected
import org.agentos.agent.home.rig.RigActivity.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Fields and key combinations that a plain keyboard test does not reach. */
internal class KeyboardEdgesTest {
  @get:Rule val rig = TakuLiveRig()

  private fun focus(field: EditText): EditText {
    if (!rig.main { field.isAttachedToWindow }) rig.show(Page.FIELDS)
    rig.tap(rig.center(field))
    rig.until("${field.tag} to take the focus") { field.isFocused }
    return field
  }

  /** [read] switches to the main thread itself, unlike the condition of [TakuLiveRig.until]. */
  private fun expectSoon(wanted: String, read: () -> String) {
    val end = System.currentTimeMillis() + 3_000
    while (read() != wanted && System.currentTimeMillis() < end) Thread.sleep(50)
    assertEquals(wanted, read())
  }

  private fun expect(field: EditText, wanted: String) = expectSoon(wanted) { rig.main { field.text.toString() } }
  private fun expectWeb(id: String, wanted: String) = expectSoon(wanted) { rig.web("document.getElementById('$id').value") }

  @Test fun aPasswordFieldTakesTheExactText() {
    val line = focus(rig.activity.line)
    rig.type("open")
    val password = focus(rig.activity.password)
    rig.type("Hunter-2 密#!")
    expect(password, "Hunter-2 密#!")
    rig.press("backspace")
    expect(password, "Hunter-2 密#")
    rig.selectAll()
    rig.type("aB3$")
    expect(password, "aB3$")
    rig.shot("after")
    expect(line, "open")
  }

  @Test fun aWebPasswordFieldTakesTheExactText() {
    rig.show(Page.WEB)
    rig.tap(rig.webCenter("secret"))
    rig.type("aB3#")
    expectWeb("secret", "aB3#")
  }

  @Test fun aNumberFieldTakesACode() {
    val number = focus(rig.activity.number)
    rig.type("482913")
    expect(number, "482913")
  }

  /** Terminals and games take characters without being a text field in Android's sense. */
  @Test fun aViewWithoutATextTypeStillTakesText() {
    val typed = StringBuilder()
    val terminal = object : View(rig.activity) {
      override fun onCheckIsTextEditor() = true
      override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        info.inputType = InputType.TYPE_NULL
        return BaseInputConnection(this, false)
      }
      override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (event.unicodeChar != 0) typed.append(event.unicodeChar.toChar())
        return true
      }
    }
    rig.main {
      terminal.isFocusableInTouchMode = true
      terminal.setOnClickListener { terminal.requestFocus() }
      rig.activity.setContentView(terminal)
    }
    Thread.sleep(500)
    rig.tap(rig.center(terminal))
    rig.until("the terminal to take the focus") { terminal.isFocused }
    rig.type("ls -la")
    rig.press("return")
    expectSoon("ls -la\n") { rig.main { typed.toString() } }
  }

  @Test fun modifiersMoveAndSelectByWordAndLine() {
    val line = focus(rig.activity.line)
    rig.type("one two three")
    rig.hotkey("option", "backspace")
    expect(line, "one two ")
    rig.hotkey("cmd", "left")
    rig.hotkey("option", "right")
    rig.type("!")
    expect(line, "one! two ")
    rig.hotkey("cmd", "shift", "right")
    rig.type("?")
    expect(line, "one!?")
    // A key sent afterwards must not find Shift or Ctrl still down.
    rig.press("left")
    rig.type("x")
    expect(line, "one!x?")
    rig.shot("after")
  }

  @Test fun tabMovesToTheNextField() {
    focus(rig.activity.line)
    rig.press("tab")
    rig.until("the next field") { rig.activity.lines.isFocused }
    rig.type("here")
    expect(rig.activity.lines, "here")
    expect(rig.activity.line, "")
  }

  @Test fun undoAndRedoWorkInAFieldAndOnAWebPage() {
    val line = focus(rig.activity.line)
    rig.type("x")
    rig.undo()
    expect(line, "")
    rig.hotkey("cmd", "shift", "z")
    expect(line, "x")
    rig.show(Page.WEB)
    rig.tap(rig.webCenter("area"))
    rig.type("y")
    expectWeb("area", "y")
    rig.undo()
    expectWeb("area", "")
    rig.hotkey("cmd", "shift", "z")
    expectWeb("area", "y")
  }

  /** The model sends tap and type together, so the text must wait for the tap to move the focus. */
  @Test fun typingStraightAfterATapGoesToTheTappedField() {
    val line = focus(rig.activity.line)
    for (round in 1..5) {
      // Changing between fields moves cursor handles and the keyboard, which are windows of their own.
      Thread.sleep(700)
      rig.together { tap(rig.center(rig.activity.password)); type("$round") }
      Thread.sleep(700)
      rig.together { tap(rig.center(line)); type("a") }
    }
    expect(line, "aaaaa")
    assertEquals(5, rig.main { rig.activity.password.text.length })
    rig.shot("after")
  }

  @Test fun tripleTapSelectsAndARefusalKeepsTheSession() {
    rig.tap(rig.center(rig.activity.touch), count = 3)
    rig.until("three taps") { rig.activity.touch.gestures.size == 3 }
    val refused = assertThrows(SkydiveRejected::class.java) { rig.type("lost") }
    assertTrue(refused.reason, refused.reason.contains("tap one first"))
    assertTrue(rig.sharing)
  }

  @Test fun aLongTextArrivesWhole() {
    val lines = focus(rig.activity.lines)
    val long = "一二三四五六七八九十".repeat(1_500)
    rig.type(long)
    expectSoon("${long.length}") { rig.main { "${lines.text.length}" } }
  }
}
