package org.agentos.agent.home.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.agentos.agent.home.apps.LaunchableApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SingleHomeSearchModelTest {
  private fun app(label: String, pkg: String, activity: String = "Launch") =
    LaunchableApp("$pkg/.$activity", pkg, label, false, false, 0)

  @Test fun liveSearchEchoKeepsComposingTextAndCaret() {
    val query = TextFieldValue("我在写cao稿", TextRange(5), TextRange(3, 6))
    assertSame(query, query.homeSearchSeed(query.text))
    val external = query.homeSearchSeed("时钟")
    assertEquals("时钟", external.text)
    assertEquals(TextRange(2), external.selection)
    assertEquals(null, external.composition)
  }

  @Test fun shortcutOrderIsTheUserOrderWithAFourSlotLimit() {
    val all = (1..6).map { app("App $it", "package$it") }
    val chosen = listOf(3, 2, 4, 1, 0, 5).map { all[it] }
    assertEquals(chosen.take(4), singleHomeOrderedApps(all, chosen.map { it.key }))
    assertEquals(emptyList<LaunchableApp>(), singleHomeOrderedApps(all, emptyList()))
  }

  @Test fun hiddenOrMissingKeysCannotLeakThroughRecentOrPinnedSuggestions() {
    val a = app("Same", "work", "A")
    val b = app("Same", "work", "B")
    val c = app("Fresh", "new")
    val visible = singleHomeApps(listOf(a, b, a, c), setOf(b.key))
    assertEquals(listOf(a, c), visible)
    assertEquals(listOf(c, a), singleHomeOrderedApps(visible, listOf(b.key, "gone", c.key, c.key, a.key), 2))
    assertEquals(emptyList<LaunchableApp>(), singleHomeApps(listOf(a, b), setOf(a.key, b.key), "work"))
  }

  @Test fun rankingIsStableAndNormalizesFullWidthCharacters() {
    val p = app("Map box", "org.store")
    val e = app("Map", "org.locate")
    val e2 = app("Map", "org.other")
    val s = app("City Map", "org.public")
    val other = app("Places", "org.map")
    val list = listOf(other, s, p, e2, e)
    assertEquals(listOf(e2, e, p, s, other), singleHomeApps(list, emptySet(), "  ＭＡＰ "))
    assertEquals(listOf(p), singleHomeApps(list, emptySet(), "box  store"))
    assertEquals(list, singleHomeApps(list, emptySet(), "  "))
  }

  @Test fun matchByObjectIdAndFindAcrossAuthorizedFields() {
    val a = HomeSearchItem("note:1", "草稿", "第二版")
    val b = HomeSearchItem("note:2", "草稿", "第一版")
    val docs = listOf(a, b, a)
    assertEquals(listOf(a, b), singleHomeMatches(docs, "草稿"))
    assertEquals(listOf(a), singleHomeMatches(docs, "第二 草稿"))
    assertEquals(emptyList<HomeSearchItem>(), singleHomeMatches(docs, "note:2"))
  }
}
