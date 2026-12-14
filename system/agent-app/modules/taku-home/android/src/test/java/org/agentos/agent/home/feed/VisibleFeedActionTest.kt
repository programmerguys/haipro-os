package org.agentos.agent.home.feed

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleFeedActionTest {
  private fun card(page: String = "a") = FeedCard.parse(JSONObject("""
    {"schema":"taku.feed-card/1","id":"note","source":{"id":"agent","app":"Notes"},
     "summary":"A note","expiresAt":100,"pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},
     "actions":{"go":{"label":"Open","intent":{"type":"open-url","url":"https://example.org/$page"}},
                "hide":{"label":"Dismiss","intent":{"type":"dismiss"}}},
     "ui":{"catalog":"taku-feed-1","spec":{"root":"r","elements":{"r":{"type":"Text","props":{"text":"Hi"}}}}}}
  """))

  private val shown = card()
  private val click = VisibleFeedAction(shown, shown.actions.getValue("go"))

  private fun changed(operation: () -> Unit) {
    assertEquals("CARD_CHANGED", assertThrows(FeedException::class.java) { operation() }.code)
  }

  @Test fun acceptsOnlyTheActionActuallyRendered() {
    assertTrue(shown.isCurrent(shown, false, 99))
    click.requireCurrent(shown, "go", false, 99)
    changed { click.requireCurrent(shown, "hide", false, 99) }
    val foreign = VisibleFeedAction(shown, card("other").actions.getValue("go"))
    changed { foreign.requireCurrent(shown, "go", false, 99) }
  }

  @Test fun reusingBothIdsDoesNotRedirectAPress() {
    val replacement = card("b")
    assertEquals(shown.motionKey, replacement.motionKey)
    assertFalse(shown.isCurrent(replacement, false, 99))
    changed { click.requireCurrent(replacement, "go", false, 99) }
    changed { click.requireCurrent(card(), "go", false, 99) }
  }

  @Test fun removedRetractedAndExpiredItemsAreUnavailableEvenBeforeRecomposition() {
    changed { click.requireCurrent(shown, "go", true, 99) }
    changed { click.requireCurrent(null, "go", false, 99) }
    changed { click.requireCurrent(shown, "go", false, 100) }
    assertFalse(shown.isCurrent(shown, true, 99))
    assertFalse(shown.isCurrent(shown, false, 100))
  }

  @Test fun dismissalMustStillMatchAtRemovalTime() {
    val dismiss = VisibleFeedAction(shown, shown.actions.getValue("hide"))
    dismiss.requireCurrent(shown, "hide", false, 99)
    changed { dismiss.requireCurrent(card("b"), "hide", false, 99) }
    changed { dismiss.requireCurrent(shown, "hide", false, 100) }
  }
}
