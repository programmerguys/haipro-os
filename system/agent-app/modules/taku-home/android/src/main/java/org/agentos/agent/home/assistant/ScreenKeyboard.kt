package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.SystemClock
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
import org.agentos.agent.live.control.ScreenGesture
import org.agentos.agent.live.control.ScreenPrimitives
import org.agentos.agent.live.control.TextEdit
import org.agentos.agent.live.skydive.SkydiveRejected

/**
 * Types into the focused field through the accessibility input connection, next to the user's own
 * keyboard. It takes any language and needs no node tree. Nothing here reads what a field contains.
 */
@RequiresApi(33)
internal class ScreenKeyboard(service: AccessibilityService) : InputMethod(service) {

  /** The last text went into a password field, so it must not be kept anywhere. */
  @Volatile var typedSecret = false
    private set

  /** Main thread. Commands go to the app in order, so nothing waits for an answer. [allowed] is asked again after waiting. */
  suspend fun perform(action: ScreenGesture.Keyboard, allowed: () -> Boolean) {
    val started = SystemClock.elapsedRealtime()
    // A tap on a field starts its input a moment later, often in a new window.
    while (!currentInputStarted || currentInputConnection == null) {
      if (SystemClock.elapsedRealtime() - started > FOCUS_MS) throw SkydiveRejected(NO_FIELD)
      delay(50)
    }
    if (!allowed()) throw SkydiveRejected("the screen is not shared right now")
    val field = currentInputEditorInfo
    val connection = currentInputConnection
    if (field == null || connection == null) throw SkydiveRejected(NO_FIELD)
    typedSecret = action is ScreenGesture.Type && isPassword(field.inputType)
    when (action) {
      is ScreenGesture.Type ->
        // Terminals and games only understand keys, and Android turns no more than one character at a time into them.
        if (field.inputType == InputType.TYPE_NULL) {
          action.text.codePoints().forEach { connection.commitText(String(Character.toChars(it)), 1, null) }
        } else connection.commitText(action.text, 1, null)
      is ScreenGesture.Edit -> when (action.action) {
        TextEdit.SELECT_ALL -> connection.performContextMenuAction(android.R.id.selectAll)
        TextEdit.COPY -> connection.performContextMenuAction(android.R.id.copy)
        TextEdit.CUT -> connection.performContextMenuAction(android.R.id.cut)
        TextEdit.PASTE -> connection.performContextMenuAction(android.R.id.paste)
        // Web pages only know these as keys.
        TextEdit.UNDO -> press(connection, ScreenGesture.Key(KeyEvent.KEYCODE_Z, ScreenPrimitives.META_CTRL))
        TextEdit.REDO ->
          press(connection, ScreenGesture.Key(KeyEvent.KEYCODE_Z, ScreenPrimitives.META_CTRL or ScreenPrimitives.META_SHIFT))
      }
      is ScreenGesture.Key -> {
        val submit = if (action.code == ScreenPrimitives.KEYCODE_ENTER && action.meta == 0) enterAction(field.imeOptions) else null
        if (submit != null) connection.performEditorAction(submit) else press(connection, action)
      }
    }
  }

  private fun press(connection: AccessibilityInputConnection, key: ScreenGesture.Key) {
    val now = SystemClock.uptimeMillis()
    fun send(action: Int, code: Int, meta: Int) = connection.sendKeyEvent(
      KeyEvent(now, now, action, code, 0, KeyEvent.normalizeMetaState(meta), KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
        KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE))
    // Android text fields extend a selection only while they have seen Shift itself go down.
    val held = MODIFIER_KEYS.filterKeys { key.meta and it != 0 }.values
    for (code in held) send(KeyEvent.ACTION_DOWN, code, key.meta)
    send(KeyEvent.ACTION_DOWN, key.code, key.meta)
    send(KeyEvent.ACTION_UP, key.code, key.meta)
    for (code in held) send(KeyEvent.ACTION_UP, code, 0)
  }

  companion object {
    /** Opening a search page can take this long before its field has the focus. */
    private const val FOCUS_MS = 2_500L
    private const val NO_FIELD = "no text field is focused, tap one first"
    private val MODIFIER_KEYS = mapOf(
      ScreenPrimitives.META_SHIFT to KeyEvent.KEYCODE_SHIFT_LEFT, ScreenPrimitives.META_CTRL to KeyEvent.KEYCODE_CTRL_LEFT,
    )

    fun isPassword(inputType: Int): Boolean {
      val variation = inputType and InputType.TYPE_MASK_VARIATION
      return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
          variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
      }
    }

    /** What Enter means on the on-screen keyboard: the field's own action, or null for the plain key. */
    fun enterAction(imeOptions: Int): Int? {
      if (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return null
      return (imeOptions and EditorInfo.IME_MASK_ACTION)
        .takeUnless { it == EditorInfo.IME_ACTION_UNSPECIFIED || it == EditorInfo.IME_ACTION_NONE }
    }
  }
}
