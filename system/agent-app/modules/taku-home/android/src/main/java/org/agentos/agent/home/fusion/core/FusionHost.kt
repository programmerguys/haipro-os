// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.agentos.agent.home.assistant.AgentGateway
import org.json.JSONObject

/**
 * Fusion Mode's host in TakuAgent (contract §3.1, docs/fusion/README.md). The Fusion parts — FM-1 … FM-6, one
 * package each under `home/fusion/` — are loaded by name from [PARTS], so adding one never edits this file or the
 * shared ones again. A part class that is not in the APK is skipped; one that throws is logged and skipped.
 *
 * Installed by `bridge/fusion/FusionInstaller` (listed in LiveOsHost.INSTALLERS) on the main thread at process
 * start. With no part in the APK — FM-0 itself — install loads nothing and starts nothing: no file observer, no
 * thread, no window. The feed reader starts with the first part.
 */
object FusionHost {
  private const val TAG = "FusionHost"
  private const val PACKAGE = "org.agentos.agent.home.fusion."

  /** A Fusion part: sets its [FusionSeams], registers its surfaces. Runs on the main thread; I/O on its own threads. */
  interface Part { fun install(context: Context) }

  val PARTS = listOf("notch.NotchPart", "ask.AskPart", "field.FieldPart", "entry.EntryPart", "wheel.WheelPart", "fleet.FleetPart")

  @Volatile private var installed = false
  @Volatile private var loadedParts: List<String> = emptyList()
  @Volatile private var reader: FusionFeedReader? = null
  @Volatile private var context: Context? = null
  /**
   * The feed, for the process's whole life. The reader writes into this one flow, never a flow of its own: parts
   * install (and some subscribe at once, on `Main.immediate`) before [startFeed] creates the reader, and a getter
   * that picked "the reader's flow, else an idle one" handed those parts the idle flow for good.
   */
  private val snapshots = MutableStateFlow(FusionSnapshot.EMPTY)
  /** Swappable so JVM tests (android.util.Log is a stub there) can capture the log. */
  @Volatile internal var log: (String, Throwable?) -> Unit = { message, error -> Log.w(TAG, message, error) }
  /** Swappable class lookup for JVM tests. */
  @Volatile internal var resolve: (String) -> Class<*>? = { name ->
    try { Class.forName(name, true, FusionHost::class.java.classLoader) } catch (_: ClassNotFoundException) { null }
  }

  /**
   * The latest snapshot (seq rule and boot re-align in [FusionFeedReader.Follower]); EMPTY until the reader started.
   * Always the same flow, so it is safe to collect at any time, before the reader exists included.
   */
  val feed: StateFlow<FusionSnapshot> = snapshots

  /** The `fusion.*` policy ports; built-in tables until a table is pushed. */
  val policy: FusionPolicy by lazy { FusionPolicy.live() }

  /** Idempotent. Loads every part in [PARTS] by name; starts the feed reader only when at least one loaded. */
  @Synchronized
  fun install(application: Application) {
    if (installed) return
    installed = true
    context = application
    loadedParts = runParts(PARTS) { it.install(application) }
    if (loadedParts.isNotEmpty()) startFeed(File(application.filesDir, FusionFeedReader.DIRECTORY))
  }

  /** A [FusionSeams.HomeRequest.MinusOne] once Home's pager is on the -1 page; [sequence] grows by one each time. */
  data class MinusOneArrival(val request: FusionSeams.HomeRequest.MinusOne, val sequence: Long)

  private val minusOne = MutableStateFlow<MinusOneArrival?>(null)

  /**
   * The -1 page's side of [FusionSeams.homeIntent]: HomeActivity drives its pager to the -1 page, then publishes the
   * request here, so the page (FM-5 / FM-6B) opens the asked tab and strip without touching HomeActivity.
   */
  val minusOneArrivals: StateFlow<MinusOneArrival?> get() = minusOne

  /** HomeActivity only, on the main thread, after the pager reached the -1 page. */
  fun arrivedMinusOne(request: FusionSeams.HomeRequest.MinusOne) {
    minusOne.value = MinusOneArrival(request, (minusOne.value?.sequence ?: 0L) + 1)
  }

  /** Parts that installed (diagnostics: `fusion/state`, tests). */
  fun parts(): List<String> = loadedParts

  /** Starts following `files/fusion/feed.json` (idempotent). */
  @Synchronized
  fun startFeed(directory: File) {
    if (reader != null) return
    reader = FusionFeedReader(directory, snapshots).also { it.start() }
  }

  /**
   * One Fusion action through the Agent gateway (`fusion` → the broker's `fusion/<operation>`), answered as the
   * gateway answers. Blocking: call it on a worker thread.
   */
  fun call(operation: String, args: JSONObject = JSONObject()): JSONObject {
    val ctx = context ?: throw IllegalStateException("FUSION_NOT_INSTALLED")
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) throw IllegalStateException("FUSION_MAIN_THREAD")
    return AgentGateway(ctx.contentResolver).call("fusion", JSONObject().put("operation", operation).put("args", args))
  }

  /** Loads and runs the named parts; returns the ones that installed. */
  internal fun runParts(names: List<String>, run: (Part) -> Unit): List<String> {
    val done = ArrayList<String>()
    for (name in names) {
      val part = try {
        instantiate(PACKAGE + name) ?: continue
      } catch (error: Throwable) {
        if (error is VirtualMachineError) throw error
        log("Fusion part $name unavailable", error)
        continue
      }
      try {
        run(part)
        done += name
      } catch (error: Throwable) {
        if (error is VirtualMachineError) throw error
        log("Fusion part $name failed", error)
      }
    }
    return done
  }

  /** A Kotlin `object` (its INSTANCE) or a class with a no-argument constructor; null when not in the APK. */
  private fun instantiate(name: String): Part? {
    val type = resolve(name) ?: return null
    require(Part::class.java.isAssignableFrom(type)) { "$name is not a FusionHost.Part" }
    val instance = runCatching { type.getField("INSTANCE").get(null) }.getOrNull()
      ?: type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    return instance as Part
  }

  /** Unit tests only. */
  internal fun resetForTest() {
    reader?.stop()
    reader = null
    snapshots.value = FusionSnapshot.EMPTY
    installed = false
    loadedParts = emptyList()
    context = null
    minusOne.value = null
    log = { message, error -> Log.w(TAG, message, error) }
    resolve = { name -> try { Class.forName(name, true, FusionHost::class.java.classLoader) } catch (_: ClassNotFoundException) { null } }
  }
}
