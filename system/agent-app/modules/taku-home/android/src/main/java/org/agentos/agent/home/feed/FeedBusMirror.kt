package org.agentos.agent.home.feed

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.agentos.agent.bridge.liveshell.data.LiveData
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
  /** Keeps the topic under the bus's 8 KB value limit. */
  const val MAX_CARDS = 12

  @Volatile private var started = false

  fun start(context: Context) {
    if (started) return
    started = true
    val app = context.applicationContext
    val repo = FeedRepository.get(app)
    CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
      repo.ensureLoaded()
      repo.state.map { project(it) }.distinctUntilChanged().collect { json ->
        runCatching { LiveData.get(app).set(TOPIC, json, 0) }
      }
    }
  }

  /** `{pins:[…], cards:[…]}`, each `{id, app, summary, label, detail, value, createdAt}`; pure, for the JVM tests. */
  fun project(state: FeedState): String {
    fun card(c: FeedCard): JSONObject = JSONObject()
      .put("id", c.id).put("app", c.app).put("summary", c.summary.take(200))
      .put("label", c.pin.label).put("detail", c.pin.detail ?: JSONObject.NULL).put("value", c.pin.value ?: JSONObject.NULL)
      .put("createdAt", c.createdAt)
    var budget = MAX_CARDS
    val pins = JSONArray().also { out -> state.pins.take(budget).forEach { out.put(card(it)) } }
    budget -= pins.length()
    val cards = JSONArray().also { out -> state.cards.take(budget.coerceAtLeast(0)).forEach { out.put(card(it)) } }
    return JSONObject().put("pins", pins).put("cards", cards).toString()
  }
}
