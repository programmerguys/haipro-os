// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import android.app.Application
import android.content.res.Configuration
import android.util.Log
import com.haipro.live.policy.Builtins
import com.haipro.live.policy.ParamsView
import com.haipro.live.policy.PortSpec
import java.io.File
import java.util.concurrent.Executors
import org.agentos.agent.bridge.liveos.LiveOsHost
import org.agentos.agent.bridge.liveos.policy.LivePolicy
import org.json.JSONObject

/**
 * Fusion FM-0's Live-OS installer (listed in LiveOsHost.INSTALLERS). It gives JS three calls and starts Home's
 * Fusion host:
 *
 * - `fusion.feed.read` → `{ok, snapshot}`: the delivered `files/fusion/feed.json` as JSON (null when absent). Reads
 *   a file: call it with `liveOsCallAsync`.
 * - `fusion.feed.wait` `{afterSeq, timeoutMs ≤ 25000, boot?}` → `{ok, snapshot, timedOut}`: returns once the file
 *   holds a seq above `afterSeq` (or another `boot`: the broker restarted), else at the timeout. Async only.
 * - `fusion.appearance` → `{ok, overApp, minusOne, systemDark}`: the `fusion.appearance.params` port and the system
 *   dark mode, in memory (sync is fine).
 *
 * It also creates `files/fusion/` (the broker delivers into it, and waits until the app made it) and, by name,
 * runs `org.agentos.agent.home.fusion.core.FusionHost.install` — a Home class this module cannot reference.
 */
object FusionInstaller : LiveOsHost.Installer {
  private const val TAG = "LiveOsFusion"
  const val READ = "fusion.feed.read"
  const val WAIT = "fusion.feed.wait"
  const val APPEARANCE = "fusion.appearance"
  val CALLS = listOf(READ, WAIT, APPEARANCE)
  /** Home's host, started by name (this module cannot reference Home); consumer-rules.pro keeps it under this name. */
  const val HOST_CLASS = "org.agentos.agent.home.fusion.core.FusionHost"

  override fun install(application: Application) {
    val filesDir: File = application.filesDir ?: throw IllegalStateException("no files directory")
    val feed = FeedFile(File(filesDir, FeedFile.DIRECTORY))
    register(feed) { appearance(application) }
    Executors.newSingleThreadExecutor { Thread(it, "liveos-fusion").apply { isDaemon = true } }.execute {
      try { feed.prepare() } catch (e: Throwable) { Log.w(TAG, "files/fusion unavailable", e) }
    }
    startHost(application)
  }

  internal fun register(feed: FeedFile, appearance: () -> JSONObject) {
    LiveOsHost.register(READ) { JSONObject().put("ok", true).put("snapshot", feed.read() ?: JSONObject.NULL).toString() }
    LiveOsHost.register(WAIT) { args -> feed.waitCall(JSONObject(args.ifBlank { "{}" })).toString() }
    LiveOsHost.register(APPEARANCE) { appearance().toString() }
  }

  private fun appearance(application: Application): JSONObject {
    val id = "fusion.appearance.params"
    val params = ParamsView(LivePolicy.slot(PortSpec.parse(Builtins.port(id)), Builtins.table(id)))
    val night = application.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    return JSONObject().put("ok", true).put("overApp", params.text("overApp")).put("minusOne", params.text("minusOne"))
      .put("systemDark", night)
  }

  private fun startHost(application: Application) {
    val type = try { Class.forName(HOST_CLASS, true, FusionInstaller::class.java.classLoader) } catch (_: ClassNotFoundException) { return }
    val instance = type.getField("INSTANCE").get(null)
    type.getMethod("install", Application::class.java).invoke(instance, application)
  }

  /** `files/fusion/feed.json`: read, and wait for a newer one. The waiting is the shared directory observer plus a monitor. */
  class FeedFile(private val directory: File) {
    private val lock = Object()
    private var changes = 0L
    private var observer: SharedDirectoryObserver.Handle? = null

    fun prepare() {
      if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IllegalStateException("cannot create $directory")
    }

    /** The current file as JSON, or null when absent or not a JSON object. */
    fun read(): JSONObject? {
      val file = File(directory, FILE)
      return try {
        if (!file.isFile || file.length() > MAX_BYTES) null else JSONObject(file.readText())
      } catch (_: Exception) {
        null
      }
    }

    fun waitCall(args: JSONObject): JSONObject {
      val after = (args.opt("afterSeq") as? Number)?.toLong() ?: -1L
      val timeout = ((args.opt("timeoutMs") as? Number)?.toLong() ?: MAX_WAIT_MS).coerceIn(0L, MAX_WAIT_MS)
      val boot = args.opt("boot") as? String
      val snapshot = await(after, boot, timeout)
      val fresh = snapshot != null && newer(snapshot, after, boot)
      return JSONObject().put("ok", true).put("snapshot", snapshot ?: JSONObject.NULL).put("timedOut", !fresh)
    }

    /** Returns the file's snapshot once it is newer than [after] (or from another boot), else at the deadline. */
    fun await(after: Long, boot: String?, timeoutMs: Long): JSONObject? {
      ensureObserver()
      val deadline = System.nanoTime() + timeoutMs * 1_000_000L
      while (true) {
        val seen = synchronized(lock) { changes }
        val now = read()
        if (now != null && newer(now, after, boot)) return now
        synchronized(lock) {
          while (changes == seen) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) return now
            // Also wakes every second: a missed event (or a directory created after we started) cannot stall the wait.
            lock.wait(minOf(left, 1_000L))
            if (changes == seen) break
          }
        }
        if (System.nanoTime() >= deadline) return read()
      }
    }

    /** Called by the observer (and tests): the file may have changed. */
    fun changed() {
      synchronized(lock) {
        changes++
        lock.notifyAll()
      }
    }

    @Synchronized
    private fun ensureObserver() {
      if (observer != null) return
      // Through the process's one observer of this directory (Home's FusionFeedReader watches it too, and a second
      // FileObserver would silence the first). A named event or a rescan tick (path null) wakes the waits; they also
      // re-read the file every second, so even a watch that cannot start yet never stalls one.
      observer = SharedDirectoryObserver.watch(directory) { _, path -> if (path == FILE || path == null) changed() }
    }

    companion object {
      const val DIRECTORY = "fusion"
      const val FILE = "feed.json"
      const val MAX_BYTES = 256 * 1024
      const val MAX_WAIT_MS = 25_000L

      fun newer(snapshot: JSONObject, after: Long, boot: String?): Boolean {
        if (boot != null && snapshot.optString("boot") != boot) return true
        return snapshot.optLong("seq", -1) > after
      }
    }
  }
}
