package org.agentos.agent.home.single

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.agentos.agent.home.HomeActivity
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.apps.HomeLayoutRepository
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.bridge.regions.RegionRuntime
import org.agentos.agent.bridge.regions.RegionIdentity
import org.agentos.agent.bridge.regions.RegionAttention
import org.agentos.agent.bridge.regions.RegionSummary
import org.json.JSONObject

internal class PendingRegion(val target: String)
internal data class HomeSheet(val name: String = "", val query: String = "")
internal const val CALENDAR = "calendar"
internal const val FOCUS_HOME = "region:home"
internal val programTargets = listOf("home", "feed", "feed.end")
internal fun programKey(name: String) = "region:$name"
internal fun itemKey(card: FeedCard) = "card:" + card.motionKey
internal fun FeedState.available(now: Long) = (pins + cards).filterNot { it.expired(now) || it.id in leaving }

/** A signed empty revision is a deliberate undo. Missing or unavailable storage is not. */
internal fun HomeState.afterCatalog(entries: List<RegionSummary>): HomeState {
  val selected = focus ?: return this
  return if (entries.any { programKey(it.target) == selected && !it.installed && it.revision != "builtin" })
    copy(focus = null, recentTools = recentTools - selected) else this
}

internal class SingleHomeStore private constructor(private val app: Context) {
  private val prefs = app.getSharedPreferences("single-home-v1", Context.MODE_PRIVATE)
  private val state = MutableStateFlow(runCatching {
    HomeState.decode(JSONObject(prefs.getString("home", "{}") ?: "{}"))
  }.getOrDefault(HomeState()))
  val data = state.asStateFlow()
  val sheet = MutableStateFlow(HomeSheet())
  val foreground = MutableStateFlow(false)
  val current = MutableStateFlow<String?>(null)
  val automatic = MutableStateFlow<Map<String, String>>(emptyMap())
  val eligible = MutableStateFlow<Map<String, RegionAttention>>(emptyMap())
  val programs = MutableStateFlow<Map<String, String?>>(emptyMap())
  val pending = MutableStateFlow<PendingRegion?>(null)
  val active get() = data.value.single

  @Synchronized fun update(base: Long? = null, change: (HomeState) -> HomeState): HomeState {
    val before = state.value
    require(base == null || base == before.revision) { "STALE_HOME" }
    val revised = change(before)
    if (revised == before) return before
    val next = revised.copy(revision = before.revision + 1)
    prefs.edit().putString("home", next.json().toString()).apply()
    state.value = next
    if (next.single != before.single) { pending.value = null; close() }
    return next
  }

  fun setShortcut(key: String, pin: Boolean, base: Long? = null) = update(base) { s ->
    if (pin) {
      val layout = HomeLayoutRepository.get(app).layout.value
      require(layout.ready && key !in layout.hidden && AppCatalog.get(app).app(key) != null) { "APP_NOT_FOUND" }
    }
    if (!pin) s.shortcut(key, false)
    else {
      val visible = HomeLayoutRepository.get(app).layout.value
      val valid = s.shortcuts.filter { it !in visible.hidden && AppCatalog.get(app).app(it) != null }
      s.copy(shortcuts = valid).shortcut(key, true)
    }
  }

  private val catalogGate = Any()
  fun loadPrograms() = synchronized(catalogGate) {
    val entries = RegionRuntime.catalog(app)
    val known = entries.filter { it.installed && RegionIdentity.desktop(it.target) }.associate { it.target to it.title }
    automatic.value = entries.filter { it.installed && it.automatic }.associate { it.target to it.revision }
    eligible.value = RegionAttention.load(app, entries)
    programs.value = known
    synchronized(this) {
      update { it.afterCatalog(entries) }
      val requested = pending.value
      if (requested != null && requested.target in known && active) {
        update { it.choose(programKey(requested.target)) }
        pending.value = null
      }
    }
  }

  @Synchronized fun select(id: String, base: Long? = null, fromUser: Boolean = false) {
    update(base) { if (fromUser) it.choose(id).feedback(id, 2) else it.choose(id) }
    // Selecting Home must not discard the conversation presentation of the same item.
    // It relinquishes its window lease on pause. Explicit route changes and undo clear it.
    pending.value = null
    current.value = id
    close()
  }

  @Synchronized fun onRendered(revision: Long, id: String?) {
    if (state.value.revision == revision) current.value = id
  }

  @Synchronized fun collapse(expected: String?, base: Long? = null, fromUser: Boolean = false): HomeState {
    val actual = current.value ?: throw IllegalStateException("NO_FOCUS")
    require(expected.isNullOrEmpty() || expected == actual) { "STALE_HOME" }
    val result = update(base) { if (fromUser) it.dismiss(actual).feedback(actual, -1) else it.dismiss(actual) }
    current.value = null
    return result
  }

  fun close() { sheet.value = HomeSheet() }
  fun overlay(name: String, query: String = "") { sheet.value = HomeSheet(name, query) }

  fun raise() {
    app.startActivity(Intent(app, HomeActivity::class.java).setAction(SHOW)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
  }

  fun openRegion(name: String) {
    require(RegionIdentity.desktop(name)) { "BAD_TARGET" }
    check(active) { "CLASSIC_HOME" }
    // An author may leave after inspection or fail validation. Never replace or
    // persist a selection until the slot actually owns a committed program.
    loadPrograms()
    if (name in programs.value) select(programKey(name)) else {
      pending.value = PendingRegion(name)
      close()
    }
    raise()
  }

  companion object {
    const val SHOW = "org.agentos.agent.home.SHOW_SINGLE"
    @Volatile private var instance: SingleHomeStore? = null
    fun get(context: Context) = instance ?: synchronized(this) {
      instance ?: SingleHomeStore(context.applicationContext).also { instance = it }
    }
  }
}
