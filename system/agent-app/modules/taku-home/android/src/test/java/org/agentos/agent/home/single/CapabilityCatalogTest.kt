package org.agentos.agent.home.single

import org.agentos.agent.bridge.regions.RegionAttention
import org.agentos.agent.home.feed.FeedState
import org.junit.Assert.*
import org.junit.Test

class CapabilityCatalogTest {
  private val programs = (1..12).associate { "cap.box_$it" to "Tool $it" }
  private val requests = mapOf("cap.box_7" to RegionAttention(60, 1100), "cap.box_9" to RegionAttention(61, 1200))
  private fun catalog(s: HomeState, now: Long = 1000L) = homeCatalog(s, programs, FeedState(), false, now, requests)
  private val a = "region:cap.box_7"
  private val b = "region:cap.box_9"

  @Test fun twelveIndependentSavedItemsShareOneFocus() {
    val s = HomeState()
    val c = catalog(s)
    assertEquals(12, c.kept.size)
    assertEquals(b, c.focus(s, null))
    assertEquals(a, c.focus(s, a))
    assertEquals(a, c.focus(s.choose(a), b))
    assertEquals(a, c.focus(s.dismiss(b), null))
    assertNull(c.focus(s.copy(suggestions = false), null))
    assertNull(catalog(s, 1200).focus(s, null))
  }
  @Test fun lastUsedIsFirstWithoutMovingPinsOrChangingFocus() {
    val original = HomeState().choose(a).choose(b).choose(a).dismiss(a)
    val reloaded = HomeState.decode(original.json())
    assertEquals(listOf(a, b), catalog(reloaded).kept.take(2).map { it.id })
    assertNull(reloaded.focus)
    assertEquals(12, catalog(reloaded).kept.size)
  }
  @Test fun preferenceIsLocalBoundedAndResettable() {
    val state = HomeState().feedback(a, 2)
    val s = HomeState.decode(state.json())
    assertEquals(state, s)
    assertEquals(a, catalog(s).focus(s, null))
    assertEquals(8, s.feedback(a, 99).affinity[a])
    assertEquals(s.affinity, s.copy(suggestions = false).feedback(b, 4).affinity)
    assertEquals(b, catalog(s.copy(affinity = emptyMap())).focus(s, null))
    assertEquals(s, s.feedback("card:unrelated", 2))
  }
}
