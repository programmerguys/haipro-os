package org.agentos.agent.bridge.liveshell.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.agentos.agent.bridge.fusion.SharedDirectoryObserver

/**
 * `TakuLiveData`: the live data bus ([LiveDataBus]) for every live surface in the shared React runtime.
 *
 * - `snapshot()` answers the merged view as JSON text; `onLiveData` carries the same text whenever it changes.
 * - `set(topic, valueJson, ttlMs)` is an in-app write (persisted in `files/live_data/local.json`).
 * - The broker's `files/live_data/bus.json` is followed through the process's [SharedDirectoryObserver] (which also
 *   creates the directory the broker delivers into); its audit re-reads within 2 s if an event was lost.
 */
class LiveDataBridgeModule : Module() {
  override fun definition() = ModuleDefinition {
    Name("TakuLiveData")
    Events(EVENT_CHANGED)

    Function("snapshot") { LiveData.get(context()).snapshot() }
    Function("set") { topic: String, valueJson: String?, ttlMs: Double? ->
      val code = LiveData.get(context()).set(topic, valueJson, ttlMs?.toLong() ?: 0L)
      mapOf("ok" to (code == null), "code" to code)
    }

    OnStartObserving(EVENT_CHANGED) { LiveData.get(context()).listen(listener) }
    OnStopObserving(EVENT_CHANGED) { LiveData.existing()?.unlisten(listener) }
    OnDestroy { LiveData.existing()?.unlisten(listener) }
  }

  private val listener: (String) -> Unit = { json -> runCatching { sendEvent(EVENT_CHANGED, mapOf("json" to json)) } }

  private fun context(): Context = appContext.reactContext?.applicationContext
    ?: throw IllegalStateException("TakuLiveData: no React context")

  companion object {
    const val EVENT_CHANGED = "onLiveData"
  }
}

/** The process's one bus; it outlives module instances (a hot cut recreates modules). */
class LiveData private constructor(filesDir: File) {
  private val directory = File(filesDir, LiveDataBus.DIRECTORY)
  internal val bus = LiveDataBus()
  private val localFile = LocalTopicsFile(directory)
  private val listeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
  private val deliveries = AtomicInteger()
  private var watch: SharedDirectoryObserver.Handle? = null
  private var signature: List<Any?>? = null
  private val timer by lazy { Handler(Looper.getMainLooper()) }
  private val expiry = Runnable { if (!bus.expireResolution()) scheduleExpiry() }

  private fun scheduleExpiry() {
    timer.removeCallbacks(expiry)
    bus.expiryDelay()?.let { timer.postDelayed(expiry, it) }
  }

  init {
    bus.onExpiryChanged = { timer.post { scheduleExpiry() } }
    bus.onResolutionChanged = {
      // Keep JS subscribers up to date when a selected value expires without another write.
      // Never persist a projection or report it as a writer event.
      timer.post { scheduleExpiry() }
      publish()
    }
    runCatching { bus.restoreLocal(read(LiveDataBus.LOCAL_FILE)) }
    readBroker()
    watch = SharedDirectoryObserver.watch(directory) { _, path ->
      when (path) {
        LiveDataBus.BROKER_FILE -> readBroker()
        null -> {
          if (stat() != signature) readBroker()
          bus.expireResolution() // Also catch a wall-clock jump or a sleeping Handler.
        }
      }
    }
  }

  fun snapshot(): String = bus.snapshot().toString()

  /** Durable mirrors preserve the original timestamp across service and activity restarts. */
  fun mirror(topic: String, valueJson: String): String? = bus.mirror(topic, valueJson) {
    persistLocal()
    publish()
  }

  fun set(topic: String, valueJson: String?, ttlMs: Long): String? {
    val code = bus.set(topic, valueJson, ttlMs)
    if (code == null) {
      persistLocal()
      publish()
    }
    return code
  }

  fun listen(listener: (String) -> Unit) { if (listener !in listeners) listeners += listener }
  fun unlisten(listener: (String) -> Unit) { listeners -= listener }

  private fun readBroker() {
    signature = stat()
    if (bus.offerBroker(read(LiveDataBus.BROKER_FILE))) publish()
  }

  private fun publish() {
    // A broker clear can race a projection delivery. Drain in order so a delayed snapshot cannot
    // become the last event after a newer one. No owner lock spans a JS callback.
    if (listeners.isEmpty() || deliveries.getAndIncrement() != 0) return
    var pending = 1
    do {
      val json = snapshot()
      listeners.forEach { runCatching { it(json) } }
      pending = deliveries.addAndGet(-pending)
    } while (pending != 0)
  }

  private fun stat(): List<Any?> = File(directory, LiveDataBus.BROKER_FILE).let { listOf(it.lastModified(), it.length()) }

  private fun read(name: String): String? = try {
    File(directory, name).takeIf { it.isFile && it.length() <= MAX_FILE_BYTES }?.readText()
  } catch (e: IOException) { null } catch (e: SecurityException) { null }

  private fun persistLocal() {
    try {
      localFile.write(bus::localJson)
    } catch (e: IOException) {
      Log.w(TAG, "cannot persist local topics", e)
    }
  }

  companion object {
    private const val TAG = "TakuLiveData"
    private const val MAX_FILE_BYTES = 1L shl 20
    @Volatile private var instance: LiveData? = null

    @Synchronized fun get(context: Context): LiveData =
      instance ?: LiveData(context.applicationContext.filesDir).also { instance = it }

    fun existing(): LiveData? = instance
  }
}

/**
 * `local.json`, written through one lock. Writers arrive on different threads (FeedBusMirror's, the JS thread's
 * `set`); without the lock two of them share `.local.json.tmp` and can rename a torn or older document over a newer
 * one. [content] is read inside the lock, so whichever write renames last carries the newest topics.
 */
internal class LocalTopicsFile(private val directory: File) {
  private val lock = Any()

  @Throws(IOException::class)
  fun write(content: () -> String) {
    synchronized(lock) {
      directory.mkdirs()
      val tmp = File(directory, ".${LiveDataBus.LOCAL_FILE}.tmp")
      tmp.writeText(content())
      if (!tmp.renameTo(File(directory, LiveDataBus.LOCAL_FILE))) {
        tmp.delete()
        throw IOException("cannot rename ${tmp.name}")
      }
    }
  }
}
