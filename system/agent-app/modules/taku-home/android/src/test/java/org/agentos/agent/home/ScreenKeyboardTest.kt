package org.agentos.agent.home

import android.view.inputmethod.EditorInfo
import org.agentos.agent.home.assistant.ScreenKeyboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
