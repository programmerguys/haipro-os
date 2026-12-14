package org.agentos.agent.home.feed

import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedBusMirrorTest {
  private fun card(id: String) = FeedCard(
    id = id, sourceId = "agent", app = "Notes", packageName = null, span = CardSpan.FULL,
    surface = CardSurface.CARD, rank = 0.0, createdAt = 123L, expiresAt = null,
    pinnedByDefault = false, summary = "A note", pin = Pin("Note", null, "2", PinIcon.Pixel("chat"), null),
    actions = mapOf("ask" to CardAction("ask", "Ask", Intent.AskTaku("private prompt"))),
    json = JSONObject().put("ui", JSONObject().put("draft", "private draft")),
  )

  @Test fun onlyPublicDisplayFieldsCrossTheBridge() {
    val raw = FeedBusMirror.project(FeedState(pins = listOf(card("a")), cards = listOf(card("b"))))
    assertFalse(raw.contains("private"))
    val data = JSONObject(raw)
    for (section in listOf("pins", "cards")) {
      val item = data.getJSONArray(section).getJSONObject(0)
      assertEquals(setOf("id", "app", "summary", "label", "detail", "value", "createdAt", "publisherKey", "motionKey"),
        item.keys().asSequence().toSet())
      assertTrue(item.isNull("detail"))
      assertEquals(123L, item.getLong("createdAt"))
    }
  }

  @Test fun publisherScopeUsesFullSourceAndNeverAnUnverifiedKeyFromJson() {
    val initial = card("a").copy(app = "a".repeat(200) + "Z", packageName = "org.demo")
    val replacement = initial.copy(app = "a".repeat(200) + "X")
    val updated = initial.copy(summary = "Changed", pin = initial.pin.copy(quantityId = "remaining"))
    assertEquals(initial.objectId, updated.objectId)
    assertEquals(initial.motionKey, updated.motionKey)
    assertFalse(initial.motionKey == replacement.motionKey)
    assertFalse(initial.motionKey == initial.copy(id = "b").motionKey)
    assertFalse(initial.objectId == replacement.objectId)
    assertFalse(initial.objectId == initial.copy(packageName = "other").objectId)
    assertFalse(initial.objectId == initial.copy(id = "b").objectId)
    val item = JSONObject(FeedBusMirror.project(FeedState(cards = listOf(updated))))
      .getJSONArray("cards").getJSONObject(0)
    assertEquals("remaining", item.getString("quantityId"))
    assertEquals(initial.objectId, item.getString("id") + ":" + item.getString("publisherKey"))
    assertTrue(item.getString("publisherKey").matches(Regex("[a-f0-9]{32}")))
    assertFalse(item.toString().contains("org.demo"))
  }

  @Test fun loadingIdleAndFailureAreDistinctEvenWithNoCards() {
    val loading = JSONObject(FeedBusMirror.project(FeedState(loading = true)))
    assertTrue(loading.getBoolean("loading"))
    assertFalse(loading.getBoolean("endReached"))
    val empty = JSONObject(FeedBusMirror.project(FeedState(endReached = true)))
    assertTrue(empty.getBoolean("endReached"))
    assertFalse(empty.getBoolean("loading"))
    assertTrue(empty.isNull("error"))
    val failure = JSONObject(FeedBusMirror.project(FeedState(error = "STATE_READ_FAILED")))
    assertEquals("STATE_READ_FAILED", failure.getString("error"))
  }

  @Test fun escapedTextFitsActualBusWithoutDroppingPinsOrShorteningIds() {
    val text = "\u0001".repeat(500)
    val all = (1..14).map {
      val card = card(it.toString().padStart(96, 'a'))
      card.copy(app = text, summary = text,
        pin = card.pin.copy(label = text.take(24), value = text.take(12), detail = text.take(32), quantityId = "x".repeat(48)))
    }
    val raw = FeedBusMirror.project(FeedState(pins = all.take(2), cards = all.drop(2), endReached = true, error = text.take(64)))
    assertNull(LiveDataBus().set(FeedBusMirror.TOPIC, raw))
    val data = JSONObject(raw)
    val ids = listOf("pins", "cards").flatMap { key ->
      val items = data.getJSONArray(key)
      (0 until items.length()).map { items.getJSONObject(it).getString("id") }
    }
    assertEquals(2, data.getJSONArray("pins").length())
    assertEquals(text.take(12), data.getJSONArray("pins").getJSONObject(0).getString("value"))
    assertEquals("x".repeat(48), data.getJSONArray("pins").getJSONObject(0).getString("quantityId"))
    assertEquals(all.take(12).map { it.id }, ids)
  }

  @Test fun summariesNeverEndInHalfAnEmoji() {
    val prefix = "a".repeat(199)
    val card = card("a").copy(summary = prefix + "🌙")
    val raw = FeedBusMirror.project(FeedState(cards = listOf(card)))
    assertEquals(prefix, JSONObject(raw).getJSONArray("cards").getJSONObject(0).getString("summary"))
  }

  @Test fun earliestExpiryFollowsTheVisibleRepositoryIncludingRowsBelowTheBusLimit() {
    val pin = card("pin").copy(expiresAt = 250L)
    val rows = (1..12).map { card("row-$it") }
    val next = card("last").copy(expiresAt = 100L)
    val state = FeedState(pins = listOf(pin), cards = rows + next)
    assertEquals(100L, state.nextExpiry())
    assertEquals(250L, state.copy(cards = rows).nextExpiry())
    assertNull(state.copy(pins = emptyList(), cards = rows).nextExpiry())
  }
}
