package org.agentos.agent.bridge.liveshell.notif

import org.agentos.agent.bridge.systemcode.PreparedProjection

/**
 * The live shell's notification shade, without Android (Wave 2B; src/liveshell/NotificationBridge.ts is the JS side).
 *
 * The core keeps one structured snapshot fed by the listener service ([LiveNotificationListenerService]) and answers
 * the four calls. Its red lines:
 * - No access, no content: while the user has not granted notification access ([NotificationAccess.permissionGranted])
 *   `listActive` answers an empty list with `permissionGranted: false`, and a revoked grant drops every record it held.
 * - Never throws into JS: every action answers `{ok, code}`; a dead PendingIntent or a disconnected listener is a code.
 *
 * Thread-safe: the listener posts on its binder thread, JS reads on its own.
 */
data class NotifAction(val title: String, val replyable: Boolean)

data class NotifRecord(
  val key: String,
  val packageName: String,
  val appLabel: String?,
  val title: String?,
  val text: String?,
  val subText: String?,
  val postTime: Long,
  val category: String?,
  val channelId: String?,
  val groupKey: String?,
  val groupSummary: Boolean,
  val ongoing: Boolean,
  val clearable: Boolean,
  val openable: Boolean,
  val replyable: Boolean,
  val actions: List<NotifAction> = emptyList(),
) {
  fun toMap(): Map<String, Any?> = linkedMapOf(
    "key" to key, "packageName" to packageName, "appLabel" to appLabel, "title" to title, "text" to text,
    "subText" to subText, "postTime" to postTime.toDouble(), "category" to category, "channelId" to channelId,
    "groupKey" to groupKey, "groupSummary" to groupSummary, "ongoing" to ongoing, "clearable" to clearable,
    "openable" to openable, "replyable" to replyable,
    "actions" to actions.map { mapOf("title" to it.title, "replyable" to it.replyable) },
  )
}

/** The listener's side of an action, implemented by the bound service. Calls may throw; the core catches. */
interface ListenerPort {
  /** Sends the content intent; false when the notification has none. */
  fun open(key: String): Boolean
  fun dismiss(key: String)
  /** Fills the first RemoteInput action with [text] and sends it; false when there is none. */
  fun reply(key: String, text: String): Boolean
}

interface NotificationAccess {
  /** The user granted this app's listener in Settings › Notification access. */
  fun permissionGranted(): Boolean
}

data class NotifAnswer(val ok: Boolean, val code: String? = null) {
  fun toMap(): Map<String, Any?> = mapOf("ok" to ok, "code" to code)

  companion object {
    val OK = NotifAnswer(true)
    fun fail(code: String) = NotifAnswer(false, code)
  }
}

class NotificationBridgeCore(private val access: NotificationAccess, val maxRecords: Int = MAX_RECORDS) {
  private val records = LinkedHashMap<String, NotifRecord>()
  private var port: ListenerPort? = null
  private val listeners = ArrayList<() -> Unit>()
  // Input epochs and visible versions differ: publishing a permutation must not run the program again.
  private val inputListeners = ArrayList<() -> Unit>()
  private var epoch = 0L
  private var defaultSnapshot: List<NotifRecord>? = null
  private var ranked: List<NotifRecord>? = null
  private var customOrderVisible = false

  /** Version bumps on every change JS can see; listeners fire outside the lock. */
  @Volatile var version: Long = 0
    private set

  val connected: Boolean @Synchronized get() = port != null

  fun attach(port: ListenerPort, active: List<NotifRecord>) {
    if (!granted()) return
    synchronized(this) {
      val sameListener = this.port === port
      this.port = port
      records.clear()
      active.forEach { records[it.key] = it }
      trim()
      invalidateOrder(carryOrder = sameListener)
    }
    notifyInputs()
  }

  fun detach(port: ListenerPort) {
    synchronized(this) {
      if (this.port !== port) return
      this.port = null
      records.clear()
      invalidateOrder()
    }
    notifyInputs()
  }

  fun posted(record: NotifRecord, source: ListenerPort? = null) {
    synchronized(this) {
      if (source != null && source !== port) return
      records.remove(record.key)
      records[record.key] = record
      trim()
      invalidateOrder(carryOrder = true)
    }
    notifyInputs()
  }

  fun removed(key: String, source: ListenerPort? = null) {
    synchronized(this) {
      if (source != null && source !== port) return
      if (records.remove(key) == null) return
      invalidateOrder(carryOrder = true)
    }
    notifyInputs()
  }

  /** `{permissionGranted, connected, notifications}`; default is ongoing first, then newest first. */
  fun listActive(): Map<String, Any?> {
    if (!granted()) {
      return mapOf("permissionGranted" to false, "connected" to false, "notifications" to emptyList<Any>())
    }
    val (connected, ordered) = synchronized(this) { (port != null) to currentOrder() }
    return mapOf("permissionGranted" to true, "connected" to connected, "notifications" to ordered.map { it.toMap() })
  }

  internal data class OrderFact(val time: Long, val ongoing: Boolean, val clearable: Boolean, val category: String?)

  /** Capture always uses the default order. No keys, app names, actions or notification text cross this boundary. */
  internal fun captureOrder(): Pair<Long, List<OrderFact>> {
    check(granted()) { NOTIF_PERMISSION }
    val (generation, base) = synchronized(this) {
      check(port != null) { NOTIF_DISCONNECTED }
      epoch to defaultOrder()
    }
    return generation to base.map { OrderFact(it.postTime, it.ongoing, it.clearable, it.category?.takeIf(CATEGORIES::contains)) }
  }

  /** Return the order the owner will actually expose, so the program receipt matches listActive. */
  internal fun projectOrder(generation: Long, ids: List<Int>): List<Int> {
    val base = synchronized(this) {
      check(port != null && generation == epoch && records.size == ids.size) { "INPUT_CHANGED" }
      defaultOrder()
    }
    return preserveShadePage(base, ids)
  }

  /** Read the same snapshot as listActive. Keep the key-to-ID mapping private to the service. */
  internal fun readOrder(generation: Long): List<Int>? {
    if (!granted()) return null
    val (base, actual) = synchronized(this) {
      if (port == null || generation != epoch) return null
      defaultOrder() to currentOrder()
    }
    val ids = base.indices.associateBy { base[it].key }
    return actual.map { ids.getValue(it.key) }
  }

  /** Only [accept] runs in the final critical section. It must be a nonblocking compare-and-swap. */
  internal fun publishOrder(generation: Long, order: List<Int>?, accept: () -> Boolean): Boolean =
    prepareOrder(generation, order)?.commit(accept) ?: false

  internal fun prepareOrder(generation: Long, order: List<Int>?): PreparedProjection? {
    val (base, previous) = synchronized(this) {
      if (port == null || generation != epoch) return null
      defaultOrder() to ranked
    }
    val next = order?.let { ids ->
      if (ids.size != base.size || ids.toSet() != base.indices.toSet()) return null
      preserveShadePage(base, ids).map(base::get)
    }
    // A grant lookup may enter Binder. Never make it while holding a service monitor.
    if (!granted()) return null
    return Ranking(generation, previous, next, (previous ?: base) != (next ?: base), next != null && next != base)
  }

  private inner class Ranking(
    val generation: Long? = null,
    val previous: List<NotifRecord>? = null,
    val next: List<NotifRecord>? = null,
    val different: Boolean = false,
    val custom: Boolean = false,
  ) : PreparedProjection {
    override val monitor: Any get() = this@NotificationBridgeCore
    private var changed = false

    override fun validLocked() = generation == null || (port != null && epoch == generation && previous === ranked)

    override fun installLocked() {
      if (generation == null) {
        epoch++ // A delayed response from the discarded program must not reinstall its order.
        changed = customOrderVisible
      } else changed = different
      ranked = next
      customOrderVisible = custom
      if (changed) version++
    }

    override fun notifyChanged() {
      if (changed) notifyListeners()
    }
  }

  internal fun prepareOrderReset(): PreparedProjection = Ranking()
  internal fun resetOrder() { prepareOrderReset().commit { true } }

  internal fun listenOrderInputs(changed: () -> Unit): () -> Unit {
    synchronized(inputListeners) { inputListeners += changed }
    return { synchronized(inputListeners) { inputListeners.remove(changed) } }
  }

  /** Called under the core lock. The immutable snapshot is reused only within one source generation. */
  private fun defaultOrder() = defaultSnapshot ?: records.values
    .sortedWith(compareByDescending<NotifRecord> { it.ongoing }.thenByDescending { it.postTime })
    .also { defaultSnapshot = it }

  private fun currentOrder() = ranked ?: defaultOrder()

  // Match controlCenterModel.visibleNotifications. Reorder within each side of its cutoff while
  // preserving the requested positions of summaries and empty rows, which do not count toward it.
  private fun preserveShadePage(base: List<NotifRecord>, proposed: List<Int>): List<Int> {
    if (base.size <= SHADE_LIMIT) return proposed
    fun visible(id: Int) = base[id].let { !it.groupSummary && (!it.title.isNullOrEmpty() || !it.text.isNullOrEmpty()) }
    val page = base.indices.asSequence().filter(::visible).take(SHADE_LIMIT + 1).toList()
    if (page.size <= SHADE_LIMIT) return proposed
    val pinned = page.take(SHADE_LIMIT).toSet()
    val (front, rest) = proposed.filter(::visible).partition { it in pinned }
    val rows = (front + rest).iterator()
    return proposed.map { if (visible(it)) rows.next() else it }
  }

  private fun invalidateOrder(carryOrder: Boolean = false) {
    val previous = if (carryOrder) ranked else null
    defaultSnapshot = null
    // An evaluation may take several frames. Keep the relative order of surviving identities
    // and leave new arrivals in their default positions. All content comes from the new snapshot.
    ranked = previous?.let { old ->
      val base = defaultOrder()
      val indices = base.indices.associateBy { base[it].key }
      val survivors = old.mapNotNull { indices[it.key] }
      val occupied = survivors.toSet()
      val remaining = survivors.iterator()
      val proposed = base.indices.map { if (it in occupied) remaining.next() else it }
      preserveShadePage(base, proposed).map(base::get)
    }
    customOrderVisible = ranked != null && ranked != defaultSnapshot
    epoch++
    version++
  }

  private fun notifyInputs() {
    notifyListeners()
    val copy = synchronized(inputListeners) { inputListeners.toList() }
    copy.forEach { runCatching { it() } }
  }

  fun open(key: String?): NotifAnswer = act(key) { port, record ->
    if (!record.openable) return@act NotifAnswer.fail(NOTIF_NOT_OPENABLE)
    if (port.open(record.key)) NotifAnswer.OK else NotifAnswer.fail(NOTIF_NOT_OPENABLE)
  }

  fun dismiss(key: String?): NotifAnswer = act(key) { port, record ->
    if (!record.clearable) return@act NotifAnswer.fail(NOTIF_NOT_CLEARABLE)
    port.dismiss(record.key)
    NotifAnswer.OK
  }

  fun reply(key: String?, text: String?): NotifAnswer {
    val body = text?.trim().orEmpty()
    if (body.isEmpty() || body.length > MAX_REPLY_CHARS) return NotifAnswer.fail(NOTIF_BAD_TEXT)
    return act(key) { port, record ->
      if (!record.replyable) return@act NotifAnswer.fail(NOTIF_NO_REPLY)
      if (port.reply(record.key, body)) NotifAnswer.OK else NotifAnswer.fail(NOTIF_NO_REPLY)
    }
  }

  fun addListener(listener: () -> Unit) = synchronized(listeners) { listeners += listener }
  fun removeListener(listener: () -> Unit) = synchronized(listeners) { listeners -= listener }

  private inline fun act(key: String?, block: (ListenerPort, NotifRecord) -> NotifAnswer): NotifAnswer {
    if (key.isNullOrEmpty()) return NotifAnswer.fail(NOTIF_NOT_FOUND)
    if (!granted()) return NotifAnswer.fail(NOTIF_PERMISSION)
    val (port, record) = synchronized(this) { port to records[key] }
    if (port == null) return NotifAnswer.fail(NOTIF_DISCONNECTED)
    if (record == null) return NotifAnswer.fail(NOTIF_NOT_FOUND)
    return try {
      block(port, record)
    } catch (_: RuntimeException) {
      // PendingIntent.CanceledException is checked in Java but not in Kotlin; the port maps it to false or throws.
      NotifAnswer.fail(NOTIF_FAILED)
    } catch (_: Exception) {
      NotifAnswer.fail(NOTIF_FAILED)
    }
  }

  private fun granted(): Boolean {
    if (try { access.permissionGranted() } catch (_: RuntimeException) { false }) return true
    // Losing the grant can precede the framework's disconnect callback.
    synchronized(this) {
      if (port == null && records.isEmpty()) return false
      records.clear()
      port = null
      invalidateOrder()
    }
    notifyInputs()
    return false
  }

  /** Oldest out first; the cap keeps a notification storm from growing the snapshot without bound. */
  private fun trim() {
    while (records.size > maxRecords) records.remove(records.keys.first())
  }

  private fun notifyListeners() {
    val copy = synchronized(listeners) { listeners.toList() }
    copy.forEach { runCatching { it() } }
  }

  companion object {
    private const val SHADE_LIMIT = 20
    // Notification.category is app-supplied, so never pass arbitrary strings to a program.
    private val CATEGORIES = setOf("alarm", "call", "email", "err", "event", "location_sharing", "msg",
      "missed_call", "navigation", "progress", "promo", "recommendation", "reminder", "service", "social",
      "status", "stopwatch", "sys", "transport", "voicemail", "workout")
    const val MAX_RECORDS = 200
    const val MAX_REPLY_CHARS = 4_000
    const val NOTIF_PERMISSION = "NOTIF_PERMISSION"
    const val NOTIF_DISCONNECTED = "NOTIF_DISCONNECTED"
    const val NOTIF_NOT_FOUND = "NOTIF_NOT_FOUND"
    const val NOTIF_NOT_OPENABLE = "NOTIF_NOT_OPENABLE"
    const val NOTIF_NOT_CLEARABLE = "NOTIF_NOT_CLEARABLE"
    const val NOTIF_NO_REPLY = "NOTIF_NO_REPLY"
    const val NOTIF_BAD_TEXT = "NOTIF_BAD_TEXT"
    const val NOTIF_FAILED = "NOTIF_FAILED"
  }
}
