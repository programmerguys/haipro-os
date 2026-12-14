package org.agentos.agent.home.single

import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.ui.singleHomeMatches
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomeStateTest {
  @Test fun onlyConfirmedRemovalReleasesPersistentFocus() {
    val original = HomeState().choose("region:home").keep("card:a", true)
    val missing = org.agentos.agent.bridge.regions.RegionSummary("home", false, null, "builtin")
    val undo = missing.copy(revision = "signed-empty")
    assertEquals(original, original.afterCatalog(listOf(missing)))
    assertEquals(original, original.afterCatalog(listOf(undo.copy(target = "feed"))))
    assertEquals(original.copy(focus = null), original.afterCatalog(listOf(undo)))
  }

  @Test fun savedAndCompletedReferencesSurviveMoreThan128ItemsAndRestart() {
    val ids = (1..257).map { "card:$it" }
    val state = ids.fold(HomeState()) { s, id -> s.keep(id, true).finish(id).opened(id) }
    val restored = HomeState.decode(JSONObject(state.json().toString()))
    assertEquals(ids.reversed(), restored.saved)
    assertEquals(ids.reversed(), restored.completed)
    assertEquals(ids.reversed().take(8), restored.recent)
    assertNull(selectFocus(restored, ids, ids.toSet(), ids.first()))
  }

  @Test fun completedItemsAreOnlyRestorableFromLiveHistory() {
    val card = FeedCard.parse(JSONObject("""
      {"schema":"taku.feed-card/1","id":"note","source":{"id":"agent","app":"Notes"},
       "summary":"Briefing","expiresAt":100,"pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},
       "ui":{"catalog":"taku-feed-1","spec":{"root":"r","elements":{"r":{"type":"Text","props":{"text":"Hi"}}}}}}
    """))
    val id = itemKey(card)
    val done = HomeState().keep(id, true).finish(id)
    val live = FeedState(pins = listOf(card))
    fun catalog(feed: FeedState, now: Long = 99) = homeCatalog(done, emptyMap(), feed, false, now)
    val history = catalog(live)
    assertTrue(singleHomeMatches(history.all.map { it.search }, "Briefing").isEmpty())
    assertNull(history.find(id))
    assertNull(history.focus(done, id))
    assertEquals(card, history.findForSelection(id)?.card)
    assertNull(catalog(live, 100).findForSelection(id))
    assertNull(catalog(live.copy(leaving = setOf(card.id))).findForSelection(id))
    assertNull(catalog(FeedState()).findForSelection(id))
    val restored = homeCatalog(done.choose(id), emptyMap(), live, false, 99)
    assertEquals(id, singleHomeMatches(restored.all.map { it.search }, "Briefing").single().id)
    assertTrue(restored.recent.isEmpty())
  }

  @Test fun defaultHomeIsQuietAndRetainsPreviousToolsAsReferences() {
    val state = HomeState()
    val catalog = homeCatalog(state, mapOf("feed" to "A", "feed.end" to "B", "chat" to "C"),
      FeedState(), false, 123L)
    assertTrue(state.single)
    assertNull(catalog.focus(state, null))
    assertEquals(listOf("region:feed", "region:feed.end"), catalog.kept.map { it.id })
    assertEquals("region:feed.end", catalog.focus(state.choose("region:feed.end"), null))
    assertEquals(CALENDAR, catalog.tools.single().id)
  }

  @Test fun uncommittedProgramsCannotReplaceTheCurrentHome() {
    val state = HomeState()
    val catalog = homeCatalog(state, emptyMap(), FeedState(), false, 123L)
    assertNull(catalog.focus(state.choose(FOCUS_HOME), null))
    assertNull(catalog.focus(state.choose("card:expired"), null))
  }

  @Test fun collapseSuppressesReoffersCompletionArchivesAndManualRestoreWins() {
    val active = HomeState().choose(FOCUS_HOME)
    val programs = mapOf("home" to "New capability")
    fun catalog(s: HomeState) = homeCatalog(s, programs, FeedState(), true, 1L)
    val hidden = active.dismiss(FOCUS_HOME)
    assertNull(catalog(hidden).focus(hidden, FOCUS_HOME))
    assertEquals(FOCUS_HOME, catalog(hidden).kept.single().id)
    val done = hidden.finish(FOCUS_HOME)
    assertTrue(catalog(done).kept.isEmpty())
    assertEquals(FOCUS_HOME, catalog(done).recent.single().id)
    val restored = done.choose(FOCUS_HOME)
    assertEquals(active, restored)
    assertNull(catalog(active).focus(HomeState(suggestions = false), null))
  }

  @Test fun archivingAnotherObjectCannotRemoveTheCurrentOne() {
    val a = HomeState().choose("region:home")
    assertEquals("region:home", a.finish("card:other").focus)
    assertNull(a.finish("region:home").focus)
  }

  @Test fun neverPreemptAnotherRetainedAction() {
    val eligible = listOf("b", "a")
    assertEquals("a", selectFocus(HomeState(), eligible, eligible.toSet(), "a"))
    assertEquals("b", selectFocus(HomeState(), eligible, setOf("b"), "a"))
    assertEquals("b", selectFocus(HomeState().choose("b"), eligible, eligible.toSet(), "a"))
  }

  @Test fun quickLaunchOrderIsExplicitAndIndependentFromRecents() {
    val saved = HomeState().shortcut("a", true).shortcut("b", true).opened("b").opened("b")
    assertEquals(listOf("a", "b"), saved.shortcuts)
    assertEquals(listOf("b"), saved.recent)
    val four = saved.shortcut("c", true).shortcut("d", true)
    assertEquals(four, four.shortcut("b", true))
    assertTrue(runCatching { four.shortcut("e", true) }.isFailure)
    assertEquals(listOf("b","c","d"), four.shortcut("a", false).shortcuts)
  }

  @Test fun serializingStoresNoBusinessContentAndSwitchingModeDoesNotDeleteAnything() {
    val s = HomeState(revision = 12, single = false, lake = false, suggestions = false).choose("region:feed.end")
      .shortcut("k", true).opened("k").keep("card:x", true)
    assertEquals(s, HomeState.decode(s.json()))
    assertEquals(s.copy(single = true), HomeState.decode(s.copy(single = true).json()))
    assertEquals(HomeState(), HomeState.decode(HomeState().json()))
  }
}
