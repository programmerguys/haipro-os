// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos

import android.app.Application
import android.util.Log
import com.haipro.live.LiveKernel
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * The Live-OS seam in TakuAgent (docs/live-os/README.md). Later PRs plug in by adding an [Installer] class whose
 * name is already listed in [INSTALLERS], and that installer [register]s named calls. JS reaches them through
 * one module function, `liveOsCall(name, argsJson)` (src/native/liveOs.ts), so no later PR edits
 * `TakuAgentModule.kt` or `HotBundleRuntime.kt` again.
 *
 * - `org.agentos.agent.bridge.liveos.policy.PolicyInstaller`: policy tables in this process (PR A2).
 * - `org.agentos.agent.bridge.liveos.state.StateInstaller`: `state.put|get|remove|keys|dump` (PR B1).
 * - `org.agentos.agent.bridge.fusion.FusionInstaller`: `fusion.feed.read|wait`, `fusion.appearance`, Home's Fusion
 *   host (Fusion FM-0, docs/fusion/README.md).
 *
 * An installer class that is not in the APK is skipped; one that throws is logged and skipped. The others still
 * install. A call never throws into JS: it answers JSON, `{"ok":false,"code":…}` on failure.
 *
 * Threading: `liveOsCall` is a synchronous Expo function, so its handler runs on the JS thread and must stay
 * in memory (no disk or Binder round trip on that path). `liveOsCallAsync` runs the same handler on a background
 * thread for anything slower. [install] runs on the main thread at process start; installers do their I/O on
 * their own threads.
 */
object LiveOsHost {
  private const val TAG = "LiveOsHost"
  const val UNKNOWN_CALL = "LIVEOS_UNKNOWN_CALL"
  const val CALL_FAILED = "LIVEOS_CALL_FAILED"
  const val BAD_NAME = "LIVEOS_BAD_NAME"
  /** Built-in call: kernel version, loaded installers and registered call names. */
  const val STATUS_CALL = "liveos.status"

  fun interface Handler { fun call(argsJson: String): String }

  interface Installer { fun install(application: Application) }

  val INSTALLERS = listOf(
    "org.agentos.agent.bridge.liveos.policy.PolicyInstaller",
    "org.agentos.agent.bridge.liveos.state.StateInstaller",
    "org.agentos.agent.bridge.fusion.FusionInstaller",
  )

  private val NAME = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){0,7}")
  private val CODE = Regex("[A-Z][A-Z0-9_]{1,95}(:[A-Za-z0-9_.-]{1,64}){0,4}")
  private val handlers = ConcurrentHashMap<String, Handler>()
  @Volatile private var installed = false
  @Volatile private var loadedInstallers: List<String> = emptyList()
  /** Swappable so JVM unit tests (where android.util.Log is a stub) can capture the log. */
  @Volatile internal var log: (String, Throwable?) -> Unit = { message, error -> Log.w(TAG, message, error) }

  init {
    handlers[STATUS_CALL] = Handler { status() }
  }

  /** Idempotent. Loads each class in [INSTALLERS] by name and runs it; a missing class is skipped. */
  @Synchronized
  fun install(application: Application) {
    if (installed) return
    installed = true
    loadedInstallers = runInstallers(INSTALLERS) { it.install(application) }
  }

  /** Registers (or replaces) a named call. Names are dotted lower-case, e.g. `state.put`. */
  fun register(name: String, handler: Handler) {
    require(NAME.matches(name) && name.length <= 96) { BAD_NAME }
    if (handlers.put(name, handler) != null) log("Live-OS call $name replaced", null)
  }

  /** Runs a registered call. Never throws: unknown → `LIVEOS_UNKNOWN_CALL`; a failure → its code. */
  fun call(name: String, argsJson: String): String {
    val handler = handlers[name] ?: return failure(UNKNOWN_CALL)
    return try {
      handler.call(argsJson)
    } catch (error: Throwable) {
      if (error is VirtualMachineError) throw error
      val message = error.message
      if (message == null || !CODE.matches(message)) log("Live-OS call $name failed", error)
      failure(if (message != null && message.length <= 160 && CODE.matches(message)) message else CALL_FAILED)
    }
  }

  /** Registered call names (diagnostics and tests). */
  fun names(): List<String> = handlers.keys.sorted()

  /** Loads and runs the named installers; returns the ones that installed. */
  internal fun runInstallers(names: List<String>, run: (Installer) -> Unit): List<String> {
    val done = ArrayList<String>()
    for (name in names) {
      val installer = try {
        instantiate(name) ?: continue
      } catch (error: Throwable) {
        if (error is VirtualMachineError) throw error
        log("Live-OS installer $name unavailable", error)
        continue
      }
      try {
        run(installer)
        done += name
      } catch (error: Throwable) {
        if (error is VirtualMachineError) throw error
        log("Live-OS installer $name failed", error)
      }
    }
    return done
  }

  /** A Kotlin `object` (its INSTANCE) or a class with a no-argument constructor; null when not in the APK. */
  private fun instantiate(name: String): Installer? {
    val type = try {
      Class.forName(name, true, LiveOsHost::class.java.classLoader)
    } catch (_: ClassNotFoundException) {
      return null
    }
    require(Installer::class.java.isAssignableFrom(type)) { "$name is not a LiveOsHost.Installer" }
    val instance = runCatching { type.getField("INSTANCE").get(null) }.getOrNull()
      ?: type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    return instance as Installer
  }

  private fun status(): String = JSONObject()
    .put("ok", true)
    .put("kernel", LiveKernel.NAME)
    .put("installed", JSONArray(loadedInstallers))
    .put("calls", JSONArray(names()))
    .toString()

  private fun failure(code: String): String = JSONObject().put("ok", false).put("code", code).toString()

  /** Unit tests only: drop registrations and the installed flag. */
  internal fun resetForTest() {
    handlers.clear()
    handlers[STATUS_CALL] = Handler { status() }
    installed = false
    loadedInstallers = emptyList()
  }
}
