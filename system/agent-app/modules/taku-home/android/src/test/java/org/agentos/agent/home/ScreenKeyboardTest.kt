package org.agentos.agent.home

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.agentos.agent.home.assistant.ScreenKeyboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenKeyboardTest {
  @Test fun enterIsTheFieldsActionOrThePlainKey() {
    assertEquals(EditorInfo.IME_ACTION_SEARCH, ScreenKeyboard.enterAction(EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI))
    assertEquals(EditorInfo.IME_ACTION_SEND, ScreenKeyboard.enterAction(EditorInfo.IME_ACTION_SEND))
    // A multi-line field names an action but asks for a line break.
    assertNull(ScreenKeyboard.enterAction(EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION))
    assertNull(ScreenKeyboard.enterAction(EditorInfo.IME_ACTION_NONE))
    assertNull(ScreenKeyboard.enterAction(EditorInfo.IME_ACTION_UNSPECIFIED))
  }

  @Test fun passwordFieldsAreRecognized() {
    val text = InputType.TYPE_CLASS_TEXT
    val number = InputType.TYPE_CLASS_NUMBER
    for (type in listOf(
      text or InputType.TYPE_TEXT_VARIATION_PASSWORD, text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
      text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, number or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
      text or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
    )) assertTrue(type.toString(16), ScreenKeyboard.isPassword(type))
    for (type in listOf(
      InputType.TYPE_NULL, text, number, text or InputType.TYPE_TEXT_VARIATION_URI, text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
      // The same bits mean something else for another class.
      InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE,
    )) assertFalse(type.toString(16), ScreenKeyboard.isPassword(type))
  }
}
