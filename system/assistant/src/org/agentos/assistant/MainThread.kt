package org.agentos.assistant

import android.content.SharedPreferences
import org.json.JSONObject
import java.io.IOException
import java.util.function.Consumer
import java.util.function.LongConsumer
import java.util.function.LongSupplier
import java.util.function.Predicate
import java.util.function.Supplier

/**
 * Which conversation is TAKU, the one persistent main conversation (Single Chat), kept here so every
 * entry reads the same answer: the chat, the Home bottom entry and the in-app side-key overlay send
 * TAKU's messages into it (BUG-0063), and agents read it with `manageAssistant mainThread/get`.
 *
 * Three states: never recorded (an older install; the chat then promotes a conversation), recorded
 * empty (TAKU was started afresh or never wrote: its next first message creates and claims a
 * thread), or a conversation ID. A recorded conversation that has since left the list (archived or
 * deleted) reads as never recorded.
 */
internal object MainThread {
    const val KEY = "main-thread"
    /** A chat load re-reports an unchanged main conversation at most this often (heals a hub that lost it). */
    const val REPORT_REFRESH_MS = 10 * 60_000L
    /** At start the broker may still be coming up (boot, a hot update): retry the report this often. */
    const val ANNOUNCE_ATTEMPTS = 6
    const val ANNOUNCE_RETRY_MS = 10_000L

    // Seams for host tests; production reads the task service's thread list and tells the broker's hub.
    @JvmField @Volatile var listThreadIds: Supplier<Set<String>> = Supplier {
        val rows = TaskRequests.control("thread/list", JSONObject()).optJSONArray("data")
        if (rows == null) emptySet() else (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.optString("id") }.toSet()
    }
    @JvmField @Volatile var sendToAmbient: Predicate<String> = Predicate { threadId ->
        NativeClient.exchange(JSONObject().put("op", "haipro").put("action", "ambient/main-thread").put("threadId", threadId), 5_000)
        true
    }
    @JvmField @Volatile var runAsync: Consumer<Runnable> = Consumer { Thread(it, "haipro-ambient-main-thread").apply { isDaemon = true }.start() }
    @JvmField @Volatile var clock: LongSupplier = LongSupplier { System.currentTimeMillis() }
    @JvmField @Volatile var pause: LongConsumer = LongConsumer { Thread.sleep(it) }
    private var reported: String? = null
    private var reportedAt = 0L

    /**
     * `{threadId: String | null}`: null when nothing usable is recorded, "" when TAKU has no thread yet.
     * Every entry that shows TAKU reads this (the chat on load, Home's bottom entry, the side key), so a
     * listed conversation found here is also reported to the ambient hub (deduplicated), and perception
     * follows TAKU without the owner switching chats first.
     */
    @JvmStatic
    fun read(prefs: SharedPreferences): JSONObject {
        if (!prefs.contains(KEY)) return JSONObject().put("threadId", JSONObject.NULL)
        val id = prefs.getString(KEY, "").orEmpty()
        if (id.isEmpty()) return JSONObject().put("threadId", "")
        val listed = id in listThreadIds.get()
        if (listed) report(id, force = false)
        return JSONObject().put("threadId", if (listed) id else JSONObject.NULL)
    }

    /** Records [threadId] ("" for none yet) as TAKU's conversation, and tells the ambient hub at once. */
    @JvmStatic
    fun write(prefs: SharedPreferences, threadId: String): JSONObject {
        if (threadId.isNotEmpty() && !AgentGatewayProtocol.isUuid(threadId)) throw IOException("INVALID_threadId")
        if (!prefs.edit().putString(KEY, threadId).commit()) throw IOException("SELECTION_SAVE_FAILED")
        report(threadId, force = true)
        return JSONObject().put("threadId", threadId)
    }

    /**
     * At Assistant start: report the recorded main conversation, off the caller's thread, retrying while
     * the broker comes up. It reports the record itself, as [write] does, without checking the thread
     * list: that check needs the task service's request directory, which an image whose
     * `/data/local/agentos` is not labeled `taku_data_file` does not let the Assistant write, and it would
     * only tell a gone conversation apart from a live one (the chat replaces a gone one and writes again).
     */
    @JvmStatic
    fun announce(prefs: SharedPreferences) {
        runAsync.accept(Runnable {
            val id = try { prefs.getString(KEY, "").orEmpty() } catch (_: Exception) { "" }
            if (id.isEmpty()) return@Runnable
            for (attempt in 1..ANNOUNCE_ATTEMPTS) {
                if (sendNow(id)) return@Runnable
                if (attempt < ANNOUNCE_ATTEMPTS) try { pause.accept(ANNOUNCE_RETRY_MS) } catch (_: InterruptedException) { return@Runnable }
            }
        })
    }

    private fun sendNow(threadId: String): Boolean {
        val sent = try { sendToAmbient.test(threadId) } catch (_: Exception) { false }
        if (sent) synchronized(this) { reported = threadId; reportedAt = clock.asLong }
        return sent
    }

    /**
     * HaiPro: the task service's ambient hub delivers perception events to TAKU's conversation, so it
     * hears every change and every start (`haipro` `ambient/main-thread`, applied while the hub follows
     * the main thread). Off the caller's thread and best effort: a broker that is down or has no hub
     * changes nothing here (the next read retries), and the owner can still set the target with `ambient/config`.
     */
    private fun report(threadId: String, force: Boolean) {
        synchronized(this) {
            val now = clock.asLong
            if (!force && threadId == reported && now - reportedAt < REPORT_REFRESH_MS) return
            reported = threadId
            reportedAt = now
        }
        runAsync.accept(Runnable {
            if (!sendNow(threadId)) synchronized(this) { if (reported == threadId) reported = null }
        })
    }

    /** Host tests: forget what was reported. */
    @JvmStatic
    fun resetReports() = synchronized(this) { reported = null; reportedAt = 0L }
}
