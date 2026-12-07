package org.agentos.agent.home

import org.agentos.agent.home.ui.HomeChatEntry
import org.agentos.agent.home.ui.HomeChatEntry.Action
import org.junit.Assert.*
import org.junit.Test

class HomeChatEntryTest {
  @Test fun aSingleTapOpensTheChatInsteadOfOnlyTogglingTheHint() {
    assertEquals(Action.OpenChat, HomeChatEntry.forTap(onCapsule = false, secondTap = false))
    assertEquals(Action.OpenChat, HomeChatEntry.forTap(onCapsule = true, secondTap = false))
  }

  @Test fun aDoubleTapOnTheArcStillOpensTheComposer() {
    assertEquals(Action.OpenComposer, HomeChatEntry.forTap(onCapsule = false, secondTap = true))
  }

  @Test fun theCapsuleIsImmediate() {
    assertFalse(HomeChatEntry.waitsForSecondTap(onCapsule = true))
    assertTrue(HomeChatEntry.waitsForSecondTap(onCapsule = false))
    // Even if a second tap were seen, the capsule means the chat.
    assertEquals(Action.OpenChat, HomeChatEntry.forTap(onCapsule = true, secondTap = true))
  }

  @Test fun onlyARealMainThreadIsPassedToTheChat() {
    val id = "aea713fe-1234-4abc-8def-0123456789ab"
    assertEquals(id, HomeChatEntry.threadExtra(id))
    assertEquals(id, HomeChatEntry.threadExtra(" $id\n"))
    for (none in listOf(null, "", "null", "none", "not-a-thread", "AEA713FE-1234-4ABC-8DEF-0123456789AB", "$id/x"))
      assertNull(none, HomeChatEntry.threadExtra(none))
  }

  @Test fun theHintNamesEveryGesture() {
    for (word in listOf("Tap to chat", "double tap", "hold"))
      assertTrue(word, HomeChatEntry.HINT.contains(word, ignoreCase = true) && HomeChatEntry.DESCRIPTION.contains(word, ignoreCase = true))
  }
}
