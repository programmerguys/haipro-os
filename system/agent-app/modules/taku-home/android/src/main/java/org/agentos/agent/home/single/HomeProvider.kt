package org.agentos.agent.home.single

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.agentos.agent.home.TakuCallerAccess
import org.agentos.agent.home.MainThread
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.apps.HomeLayoutRepository
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.ui.singleHomeApps
import org.agentos.agent.home.ui.singleHomeMatches
import org.json.JSONArray
import org.json.JSONObject

class HomeProvider : ContentProvider() {
  override fun onCreate() = true
  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    fun reply(data: JSONObject) = Bundle().apply { putString("result", data.toString()) }
    fun error(reason: String) = reply(JSONObject().put("ok", false).put("code", reason))
    val app = context?.applicationContext ?: return error("NOT_READY")
    if (!TakuCallerAccess.isAllowed(app, Binder.getCallingUid(), "taku.root")) return error("PERMISSION_DENIED")
    val token = Binder.clearCallingIdentity()
    try {
      val p = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
      val base = if (p.has("revision")) p.getLong("revision") else null
      val store = SingleHomeStore.get(app)
      val query = p.optString("query").take(256)
      val id = p.optString("id")
      val config = app.resources.configuration
      val zh = config.locales[0].language == "zh"
      val feed = FeedRepository.get(app)
      if (method in setOf("status", "list", "search", "select", "keep", "finish")) store.loadPrograms()
      fun catalog() = homeCatalog(store.data.value, store.programs.value, feed.state.value, zh, System.currentTimeMillis(), store.eligible.value)
      val result = when (method) {
        "status" -> catalog().let { entries -> store.data.value.json().put("foreground", store.foreground.value)
          .put("sheet", store.sheet.value.name).put("query", store.sheet.value.query)
          .put("current", store.current.value ?: JSONObject.NULL)
          .put("reserved", store.pending.value?.target ?: JSONObject.NULL)
          .put("eligible", JSONArray(entries.priority.filter { it in entries.ids }))
          .put("targets", JSONArray((programTargets + store.programs.value.keys).distinct())).put("available", entries.all.size) }
        "list" -> catalog().let { all ->
          JSONObject().put("kept", JSONArray(all.kept.map(HomeObject::json)))
            .put("updates", JSONArray(all.updates.map(HomeObject::json)))
            .put("completed", JSONArray(all.recent.map(HomeObject::json)))
            .put("tools", JSONArray(all.tools.map(HomeObject::json)))
        }
        "search" -> {
          val home = HomeLayoutRepository.get(app).layout.value
          val apps = if (!home.ready) emptyList() else singleHomeApps(AppCatalog.get(app).apps.value, home.hidden, query)
          val hits = singleHomeMatches(catalog().all.map { it.search }, query)
          JSONObject().put("appsReady", home.ready)
            .put("apps", JSONArray(apps.map { JSONObject().put("key", it.key).put("label", it.label) }))
            .put("items", JSONArray(hits.map { JSONObject().put("id", it.id).put("title", it.title) }))
        }
        "launchVisible" -> MainThread.call(onTimeout = { IllegalStateException("MAIN_BUSY") }) {
          val key = p.getString("key")
          val layout = HomeLayoutRepository.get(app).layout.value
          val apps = AppCatalog.get(app)
          require(layout.ready && key !in layout.hidden && apps.app(key) != null) { "APP_NOT_FOUND" }
          check(apps.launch(key)) { "LAUNCH_FAILED" }
          store.update { it.opened(key) }
          JSONObject().put("effect", "launched")
        }
        "resetAffinity" -> store.update(base) { it.copy(affinity = emptyMap()) }.json()
        "mode" -> {
          val mode = p.getString("value")
          require(mode == "classic" || mode == "single") { "INVALID_MODE" }
          store.update(base) { it.copy(single = mode == "single") }.json()
        }
        "wallpaper" -> {
          val value = p.getString("value")
          require(value == "lake" || value == "original") { "INVALID_WALLPAPER" }
          store.update(base) { it.copy(lake = value == "lake") }.json()
        }
        "suggestions" -> store.update(base) { it.copy(suggestions = p.getBoolean("enabled")) }.json()
        "shortcut" -> store.setShortcut(p.getString("key"), p.getBoolean("pinned"), base).json()
        "open" -> {
          check(store.active) { "CLASSIC_HOME" }
          val destination = p.optString("destination", "home")
          require(destination in setOf("home", "search", "kept", "calendar", "options", "history")) { "BAD_DESTINATION" }
          if (destination == "home") store.close() else store.overlay(destination, query)
          store.raise()
          JSONObject().put("requested", destination)
        }
        "select", "keep", "finish" -> {
          check(store.active) { "CLASSIC_HOME" }
          val available = catalog()
          val entry = requireNotNull(if (method == "select") available.findForSelection(id) else available.find(id)) { "ITEM_NOT_FOUND" }
          when (method) {
            "select" -> {
              when {
                entry.id == CALENDAR -> store.overlay(CALENDAR)
                entry.card != null -> require(feed.editIfCurrent(entry.card) { store.select(id, base) }) { "ITEM_NOT_FOUND" }
                else -> store.select(id, base)
              }
              store.raise()
              JSONObject().put("requested", id)
            }
            "keep" -> {
              require(entry.card != null) { "NOT_A_FEED_ITEM" }
              store.update(base) { it.keep(id, p.getBoolean("enabled")) }.json()
            }
            else -> {
              require(entry.id != CALENDAR) { "INVALID_ITEM" }
              store.update(base) { it.finish(id) }.json()
            }
          }
        }
        "collapse" -> store.collapse(id, base).json()
        else -> return error("UNKNOWN_METHOD")
      }
      return reply(JSONObject().put("ok", true).put("result", result))
    } catch (e: Exception) {
      val code = e.message?.takeIf { it.matches(Regex("[A-Z_]{2,52}")) } ?: "INVALID_ARGUMENT"
      return error(code)
    } finally { Binder.restoreCallingIdentity(token) }
  }
  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
  override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
}
