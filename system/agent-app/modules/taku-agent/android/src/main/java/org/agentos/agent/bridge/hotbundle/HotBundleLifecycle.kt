package org.agentos.agent.bridge.hotbundle

import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler
import java.util.IdentityHashMap
import java.util.concurrent.Executor

/**
 * Opt-in marker for an Activity that shows React content without being a [DefaultHardwareBackBtnHandler]
 * (every ReactActivity and Taku Home's HomeActivity already are one, see [ReactForegroundTracker.hostsReact]).
 */
interface HotBundleReactHostActivity

/**
 * Which resumed Activities actually show this process's React root. The watchdog's 1.5 s first-frame
 * deadline is only meaningful while one of them is in front of the user: a purely native page
 * (ServiceSetupActivity, MenuReviewActivity, …) renders no JS frame, and neither does a backgrounded app,
 * so arming (or staying armed) there would quarantine a healthy build. Activities are tracked by identity
 * ([IdentityHashMap]): two instances of one class are two hosts, and `equals` overrides cannot merge them.
 * All calls come from the main thread (ActivityLifecycleCallbacks); [foreground] may be read anywhere.
 */
class ReactForegroundTracker(private val hostsReact: (Any) -> Boolean = Companion::hostsReact) {
  private val resumed = IdentityHashMap<Any, Unit>()
  @Volatile var foreground: Boolean = false
    private set

  /** Returns true when [activity] is a React host (it now counts as the foreground React root). */
  @Synchronized
  fun onResumed(activity: Any): Boolean {
    if (!hostsReact(activity)) return false
    resumed[activity] = Unit
    foreground = true
    return true
  }

  /** Paused, stopped or destroyed. Returns true when this left no React host in front (foreground → false). */
  @Synchronized
  fun onLeft(activity: Any): Boolean {
    if (resumed.remove(activity) == null) return false
    if (resumed.isNotEmpty()) return false
    foreground = false
    return true
  }

  companion object {
    /** ReactActivity implements DefaultHardwareBackBtnHandler, as does every Activity handed to `ReactHost.onHostResume`. */
    fun hostsReact(activity: Any): Boolean = activity is DefaultHardwareBackBtnHandler || activity is HotBundleReactHostActivity
  }
}

/**
 * Arms / disarms the watchdog on its own lightweight executor, never behind the staging I/O queue (an
 * inbox copy or a hot cut waiting on the JS barrier can take seconds). Each request captures the plan it
 * was made for and is dropped when it runs if the plan's generation ([LaunchPlan.launchAt] + slot) moved
 * on meanwhile (a rollback or hot cut happened) or React left the foreground: a stale arm would start a
 * deadline for a launch that no longer exists.
 */
class HotBundleArmer(
  private val executor: Executor,
  private val plan: () -> LaunchPlan?,
  private val foreground: () -> Boolean,
  private val arm: (LaunchPlan) -> Unit,
  private val disarm: () -> Unit,
) {
  fun request() {
    val captured = plan() ?: return
    if (captured.slot == Slot.BUILTIN || !foreground()) return
    executor.execute {
      val now = plan()
      if (now == null || now.launchAt != captured.launchAt || now.slot != captured.slot || !foreground()) return@execute
      arm(captured)
    }
  }

  /**
   * React left the foreground: stop the deadline and survival timers (a re-arm on the next React resume
   * starts a fresh window). Re-checked on the executor so a quick React → React hand-over keeps it armed.
   */
  fun background() {
    executor.execute { if (!foreground()) disarm() }
  }
}

/**
 * Admission of JS's `hotBundleCommitReady()`. A commit settles a TRIAL for good (rollback floor moves
 * up), so it is accepted only for a TRIAL launch that React Native actually loaded, and only while a
 * React host is in front of the user. A report that arrives before the React Activity resumed (JS can
 * paint a root first) is held and replayed once React is in front, so a healthy build is never left to
 * time out. The commit itself (state fsync) runs on [executor], never on the JS thread.
 */
class HotBundleCommitGate(private val executor: Executor, private val commit: (LaunchPlan) -> Unit) {
  private var deferred: LaunchPlan? = null

  @Synchronized
  fun request(plan: LaunchPlan?, delivered: LaunchPlan?, foreground: Boolean): String {
    val current = plan?.takeIf { it.slot != Slot.BUILTIN } ?: return BUILTIN
    if (!current.trial) return NOT_TRIAL
    // Never commit a build React Native did not load (e.g. a plan resolved but the loader fell back).
    if (!current.sameLaunch(delivered)) return UNDELIVERED
    if (current.drill == "withhold-commit") return WITHHELD
    if (!foreground) {
      deferred = current
      return DEFERRED
    }
    deferred = null
    executor.execute { commit(current) }
    return SCHEDULED
  }

  /** React is in front (and drew a frame): replays a held report if it is still for [plan]'s launch. */
  @Synchronized
  fun onForeground(plan: LaunchPlan?): Boolean {
    val waiting = deferred ?: return false
    deferred = null
    if (!waiting.sameLaunch(plan)) return false
    executor.execute { commit(waiting) }
    return true
  }

  /** A new launch (rollback, hot cut) makes any held report meaningless. */
  @Synchronized
  fun reset() { deferred = null }

  companion object {
    const val BUILTIN = "builtin"
    const val NOT_TRIAL = "not-trial"
    const val UNDELIVERED = "undelivered"
    const val WITHHELD = "withheld"
    const val DEFERRED = "deferred"
    const val SCHEDULED = "scheduled"
  }
}

/** Starts one `ReactHost.reload`; calls [done] with null on success (or a superseded reload) or the failure. */
fun interface ReloadAttempt {
  fun start(reason: String, done: (Throwable?) -> Unit)
}

/**
 * A reload whose Task faults leaves the single ReactHost without a JS runtime: a white screen nobody
 * reports. On failure the plan falls back to the APK's own bundle ([fallbackToBuiltin] returns false
 * when it already was the APK bundle) and reloads once more; if that fails too it is logged loudly.
 */
class HotBundleReloadGuard(
  private val attempt: ReloadAttempt,
  private val fallbackToBuiltin: () -> Boolean,
  private val log: (String, Throwable?) -> Unit,
) {
  fun reload(reason: String) {
    attempt.start(reason) { error ->
      if (error == null) return@start
      log("reload failed ($reason)", error)
      if (!fallbackToBuiltin()) {
        log("reload failed on the APK bundle itself; React stays down until the next launch", error)
        return@start
      }
      attempt.start("hot-bundle fallback to the APK bundle after: $reason") { second ->
        if (second != null) log("APK-bundle fallback reload failed too; React stays down until the next launch", second)
      }
    }
  }
}

/** Launch timestamps alone are insufficient: two different builds can be launched within one clock tick. */
internal fun LaunchPlan.sameLaunch(other: LaunchPlan?): Boolean =
  other != null && launchAt == other.launchAt && slot == other.slot && buildId == other.buildId

/** Release a native hold once, on the actual commit or the first delivered frame of its fallback. */
internal class CutSettlement(private val settle: () -> Unit) {
  private var target: LaunchPlan? = null

  @Synchronized fun expect(plan: LaunchPlan) { target = plan }

  @Synchronized fun finish(current: LaunchPlan, result: CommitResult?): Boolean {
    if (!current.sameLaunch(target)) return false
    if (current.trial && (result !is CommitResult.Committed || result.buildId != current.buildId || result.slot != current.slot)) return false
    if (result is CommitResult.Ignored) return false
    target = null
    settle()
    return true
  }
}
