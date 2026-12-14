package org.agentos.agent.home.feed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent as AndroidIntent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.agentos.agent.bridge.liveshell.data.LiveData
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONArray
import org.json.JSONObject

/**
 * The feed after the prefab Feed page: a data source on the live data bus, not a UI.
 *
 * Publishers keep their contract (`content://org.agentos.agent.home-feed` `feed/publish`: Taku Memory reminders,
 * dining reservations, an Agent's `content call`), and [FeedRepository] keeps storing, ordering and expiring their
 * cards. This mirror projects what it holds onto the `feed.cards` topic, so any live surface an Agent writes can show
 * them (`useLiveData('feed.cards')`). It carries what a surface needs to draw and act on a card, never the old
 * json-render body.
 */
object FeedBusMirror {
  const val TOPIC = "feed.cards"
  /** Maximum number of summaries, with pinned cards first. */
  const val MAX_CARDS = 12

  @Volatile private var started = false

  @Synchronized fun start(context: Context) {
    if (started) return
    started = true
    val app = context.applicationContext
    // Opening the database and persisting local.json must not block Home's first frame.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    scope.launch {
      val repo = try {
        FeedRepository.get(app)
      } catch (failure: FeedException) {
        started = false
        deliver(app, project(FeedState(error = failure.code)))
        return@launch
      }
      // Like the mirror, this receiver is registered once for the life of Home's process.
      val filter = IntentFilter(AndroidIntent.ACTION_TIME_CHANGED).apply { addAction(AndroidIntent.ACTION_SCREEN_ON) }
      ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: AndroidIntent) {
          scope.launch { repo.refreshClock() }
        }
      }, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
      repo.ensureLoaded()
      repo.state.map { project(it) }.distinctUntilChanged().collect { json ->
        deliver(app, json)
      }
    }
  }

  private fun deliver(app: Context, json: String) {
    val failure = runCatching { LiveData.get(app).mirror(TOPIC, json) }.getOrElse { "STORE_FAILED" }
    if (failure != null) Log.w("FeedBusMirror", "Cannot update $TOPIC: $failure")
  }

  /** Measure serialized characters, including JSON escaping. Keep IDs intact and never send the
   * original ui.spec, selections, action parameters or draft text to a live surface. */
  fun project(state: FeedState): String {
    val normal = encode(state, 200)
    if (normal.length <= LiveDataBus.MAX_VALUE_CHARS) return normal
    // Keep IDs and the full 12-character value. Bound the four other fields even
    // when each UTF-16 unit needs a six-character JSON escape.
    return encode(state, 8)
  }

  private fun encode(state: FeedState, limit: Int): String {
    fun card(c: FeedCard): JSONObject = JSONObject()
      .put("id", c.id).put("app", c.app.preview(limit)).put("summary", c.summary.preview(limit))
      .put("label", c.pin.label.preview(limit)).put("detail", c.pin.detail?.preview(limit) ?: JSONObject.NULL)
      .put("value", c.pin.value ?: JSONObject.NULL)
      .put("motionKey", c.motionKey).put("publisherKey", c.publisherKey).put("quantityId", c.pin.quantityId)
      .put("createdAt", c.createdAt)
    var budget = MAX_CARDS
    val pins = JSONArray().also { out -> state.pins.take(budget).forEach { out.put(card(it)) } }
    budget -= pins.length()
    val cards = JSONArray().also { out -> state.cards.take(budget.coerceAtLeast(0)).forEach { out.put(card(it)) } }
    return JSONObject().put("pins", pins).put("cards", cards)
      .put("loading", state.loading).put("endReached", state.endReached)
      .put("error", state.error?.take(64) ?: JSONObject.NULL).toString()
  }
}

/** Keep UTF-16 surrogate pairs together when a projected display string is shortened. */
internal fun String.preview(limit: Int): String {
  if (limit <= 0) return ""
  if (length <= limit) return this
  return take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit)
}
