package org.agentos.agent.bridge.devwifi

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Keeps Wi-Fi out of power-save while a debuggable build is in the foreground, so Metro's `/hot`
 * WebSocket frames are not held for the AP's DTIM beacon interval (~100 ms per frame in PSM).
 * docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.2.
 *
 * The lock is [WifiManager.WIFI_MODE_FULL_LOW_LATENCY] (API 29+), not reference counted, held only
 * between the first resumed Activity and the last paused or destroyed one; Android itself also ignores
 * it while the screen is off or the app is backgrounded. Release builds never get here: [install]
 * returns before touching WifiManager or registering a callback. A missing WAKE_LOCK permission (it is
 * declared only in the debug manifest), a null WifiManager or any platform error turns the controller
 * off for the rest of the process instead of crashing or retrying on every resume.
 */
class DevWifiLowLatencyController(
  private val enabled: Boolean,
  private val createLock: () -> LowLatencyLock?,
  private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
  /** The platform lock, behind an interface so the policy runs in plain JVM tests. */
  interface LowLatencyLock {
    val isHeld: Boolean
    fun acquire()
    fun release()
  }

  private val resumed: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
  private var lock: LowLatencyLock? = null
  private var broken = false

  val held: Boolean @Synchronized get() = lock?.let { runCatching { it.isHeld }.getOrDefault(false) } ?: false
  val active: Boolean @Synchronized get() = enabled && !broken

  @Synchronized
  fun onResumed(owner: Any) {
    if (!active) return
    resumed += owner
    acquire()
  }

  @Synchronized
  fun onPaused(owner: Any) = leave(owner)

  @Synchronized
  fun onDestroyed(owner: Any) = leave(owner)

  /** Drop every owner and the lock, e.g. when the process is going away. */
  @Synchronized
  fun releaseAll() {
    resumed.clear()
    release()
  }

  private fun leave(owner: Any) {
    if (!enabled) return
    resumed -= owner
    if (resumed.isEmpty()) release()
  }

  private fun acquire() {
    val current = lock ?: try {
      createLock()?.also { lock = it } ?: return disable("WifiManager unavailable", null)
    } catch (e: Exception) {
      return disable("low-latency Wi-Fi lock unavailable", e)
    }
    try {
      if (!current.isHeld) current.acquire()
    } catch (e: SecurityException) {
      disable("WAKE_LOCK not granted; low-latency Wi-Fi off", e)
    } catch (e: RuntimeException) {
      disable("low-latency Wi-Fi lock acquire failed", e)
    }
  }

  private fun release() {
    val current = lock ?: return
    try {
      if (current.isHeld) current.release()
    } catch (e: RuntimeException) {
      // A non-reference-counted lock that is no longer held throws; nothing is left to release.
      log("low-latency Wi-Fi lock release failed", e)
    }
  }

  private fun disable(reason: String, error: Throwable?) {
    broken = true
    resumed.clear()
    release()
    log(reason, error)
  }

  companion object {
    private const val TAG = "DevWifiLowLatency"
    private const val LOCK_TAG = "taku:dev-hmr-low-latency"
    /** WIFI_MODE_FULL_LOW_LATENCY exists from API 29 (Q). */
    const val MIN_SDK_LOW_LATENCY = 29

    @Volatile private var installed: DevWifiLowLatencyController? = null

    /**
     * Debug-only opt-out for A/B measurements on one APK:
     * `adb shell run-as org.agentos.agent touch files/dev_wifi_lock_off`, then restart the app.
     */
    const val OPT_OUT_FILE = "dev_wifi_lock_off"

    /** Debuggable app on API 29+ that has not opted out; anything else (every release build) installs nothing. */
    fun shouldEnable(debuggable: Boolean, sdkInt: Int, optedOut: Boolean = false): Boolean =
      debuggable && sdkInt >= MIN_SDK_LOW_LATENCY && !optedOut

    @Synchronized
    fun install(application: Application) {
      if (installed != null) return
      val debuggable = (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
      if (!shouldEnable(debuggable, Build.VERSION.SDK_INT)) return
      if (!shouldEnable(debuggable, Build.VERSION.SDK_INT, optedOut = File(application.filesDir, OPT_OUT_FILE).exists())) {
        Log.i(TAG, "debug build: low-latency Wi-Fi lock off ($OPT_OUT_FILE present)")
        return
      }
      val controller = DevWifiLowLatencyController(true, { platformLock(application) }) { message, error ->
        Log.w(TAG, message, error)
      }
      installed = controller
      application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) = controller.onResumed(activity)
        override fun onActivityPaused(activity: Activity) = controller.onPaused(activity)
        override fun onActivityDestroyed(activity: Activity) = controller.onDestroyed(activity)
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
      })
      Log.i(TAG, "debug build: low-latency Wi-Fi lock follows the foreground Activity")
    }

    private fun platformLock(context: Context): LowLatencyLock? {
      val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
      val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, LOCK_TAG).apply { setReferenceCounted(false) }
      return object : LowLatencyLock {
        override val isHeld: Boolean get() = lock.isHeld
        override fun acquire() = lock.acquire()
        override fun release() = lock.release()
      }
    }
  }
}
