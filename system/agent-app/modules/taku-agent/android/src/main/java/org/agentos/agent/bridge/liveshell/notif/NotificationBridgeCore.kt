package org.agentos.agent.bridge.liveshell.notif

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

  /** Version bumps on every change JS can see; listeners fire outside the lock. */
  @Volatile var version: Long = 0
    private set

  val connected: Boolean @Synchronized get() = port != null

  fun attach(port: ListenerPort, active: List<NotifRecord>) {
    synchronized(this) {
      this.port = port
      records.clear()
      active.forEach { records[it.key] = it }
      trim()
      version++
    }
    notifyListeners()
  }

  fun detach(port: ListenerPort) {
    synchronized(this) {
      if (this.port !== port) return
      this.port = null
      // Content stays only as long as the grant does; a disconnected listener may come back with the same grant.
      version++
    }
    notifyListeners()
  }

  fun posted(record: NotifRecord) {
    synchronized(this) {
      records.remove(record.key)
      records[record.key] = record
      trim()
      version++
    }
    notifyListeners()
  }

  fun removed(key: String) {
    val changed = synchronized(this) { (records.remove(key) != null).also { if (it) version++ } }
    if (changed) notifyListeners()
  }

  /** `{permissionGranted, connected, notifications}`; newest first, ongoing ones ahead of the rest. */
  fun listActive(): Map<String, Any?> {
    val granted = granted()
    synchronized(this) {
      if (!granted) {
        if (records.isNotEmpty()) { records.clear(); version++ }
        return mapOf("permissionGranted" to false, "connected" to (port != null), "notifications" to emptyList<Any>())
      }
      val ordered = records.values.sortedWith(compareByDescending<NotifRecord> { it.ongoing }.thenByDescending { it.postTime })
      return mapOf("permissionGranted" to true, "connected" to (port != null), "notifications" to ordered.map { it.toMap() })
    }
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

  private fun granted(): Boolean = try { access.permissionGranted() } catch (_: RuntimeException) { false }

  /** Oldest out first; the cap keeps a notification storm from growing the snapshot without bound. */
  private fun trim() {
    while (records.size > maxRecords) records.remove(records.keys.first())
  }

  private fun notifyListeners() {
    val copy = synchronized(listeners) { listeners.toList() }
    copy.forEach { runCatching { it() } }
  }

  companion object {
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
