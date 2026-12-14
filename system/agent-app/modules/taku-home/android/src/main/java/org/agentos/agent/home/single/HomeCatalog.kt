package org.agentos.agent.home.single

import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.ui.HomeSearchItem
import org.json.JSONObject
import org.agentos.agent.bridge.regions.RegionIdentity
import org.agentos.agent.bridge.regions.RegionAttention

/** No copies of feed bodies, user input, or executable source are persisted here. */
internal data class HomeObject(
  val id: String, val title: String, val note: String, val type: String,
  val card: FeedCard? = null, val target: String? = null,
) {
  val search get() = HomeSearchItem(id, title, note)
  fun json() = JSONObject().put("id", id).put("kind", type).put("title", title).put("detail", note)
    .put("target", target ?: JSONObject.NULL).put("cardId", card?.id ?: JSONObject.NULL)

  /** A press can outlive a search result or history row. Validate both sources before selection. */
  fun openIfCurrent(store: SingleHomeStore, feed: FeedRepository, revision: Long, open: (String) -> Unit) {
    fun select() = synchronized(store) {
      if (store.data.value.revision == revision && (target == null || target in store.programs.value)) open(id)
    }
    if (card != null) feed.editIfCurrent(card) { select() } else select()
  }
}

internal data class HomeCatalog(
  val kept: List<HomeObject>,
  val updates: List<HomeObject>,
  val recent: List<HomeObject>,
  val tools: List<HomeObject>,
  val priority: List<String>,
) {
  // Both search clients and automatic focus use this list. Completed items are history-only.
  val all = (kept + updates + tools).distinctBy { it.id }
  val ids = all.map { it.id }.toSet()
  fun find(key: String?) = all.firstOrNull { it.id == key }
  fun findForSelection(key: String) = find(key) ?: recent.firstOrNull { it.id == key }
  fun focus(state: HomeState, retained: String?): String? {
    return selectFocus(state, priority, ids, retained)
  }
}

internal fun homeCatalog(
  state: HomeState, programs: Map<String, String?>, feed: FeedState, zh: Boolean, now: Long,
  eligible: Map<String, RegionAttention> = emptyMap(),
): HomeCatalog {
  val items = feed.available(now).map { card ->
    HomeObject(itemKey(card), card.summary, listOfNotNull(card.app, card.pin.value).joinToString(" · "), "feed", card)
  }
  val apps = programs.mapNotNull { (target, title) ->
    if (!RegionIdentity.desktop(target)) return@mapNotNull null
    val label = when (target) {
      "home" -> if (zh) "桌面工具" else "Home tool"
      "feed" -> if (zh) "已留工具 1" else "Saved tool 1"
      "feed.end" -> if (zh) "已留工具 2" else "Saved tool 2"
      else -> target.removePrefix("cap.").replace('_', ' ').replace('-', ' ')
    }
    HomeObject(programKey(target), title ?: label, if (zh) "在桌面继续" else "Continue on Home", "program", target = target)
  }
  val pinned = feed.pins.map { itemKey(it) }.toSet()
  val all = items + apps
  val lookup = all.associateBy { it.id }
  val completed = state.completed.toHashSet()
  val saved = (state.saved.mapNotNull(lookup::get) + state.recentTools.mapNotNull(lookup::get) +
    apps + items.filter { it.id in pinned })
    .distinctBy { it.id }.filterNot { it.id in completed }
  val savedIds = saved.mapTo(HashSet()) { it.id }
  val others = items.filter { it.id !in completed && it.id !in savedIds }
  // Existing pin means keep handy, not permission to take over the screen. Promote only
  // expiring actionable information or an explicitly authored Home projection.
  val relevant = items.filter {
    it.card?.expiresAt?.let { end -> end > now && end - now <= 60 * 60_000L } == true
  }.sortedBy { it.card?.expiresAt }.map { it.id }
  val calendar = HomeObject(CALENDAR, if (zh) "日历" else "Calendar",
    if (zh) "查看周历与日期" else "Weeks and dates", "calendar")
  val proposed = eligible.entries.asSequence().filter {
    it.value.until > now && it.key in programs && RegionIdentity.personal(it.key)
  }.sortedWith(compareByDescending<Map.Entry<String, RegionAttention>> {
    it.value.priority + (state.affinity[programKey(it.key)] ?: 0)
  }.thenBy { it.value.until }.thenBy { it.key }).map { programKey(it.key) }.toList()
  return HomeCatalog(saved, others, state.completed.mapNotNull(lookup::get), listOf(calendar), relevant + proposed + FOCUS_HOME)
}
