// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSeams

/**
 * FM-4's part (contract §3.5): the text-menu entry 「Taku」 (`ACTION_PROCESS_TEXT`) and the share-sheet entry
 * (`ACTION_SEND` / `SEND_MULTIPLE`). Both components are declared disabled; this part enables or disables them from
 * `fusion.entry.params` (`processText`, `share`), and follows a pushed table within [POLL_MS]: red line R10, a switched
 * off entry is really gone from the system text menu and the share sheet (`pm query-activities` finds nothing).
 *
 * It also installs the `entry` Agent port ([EntryAgent]): the same state and actions the bar and the card offer.
 */
object EntryPart : FusionHost.Part {
  private const val TAG = "FusionEntry"
  /** How often the policy's table sequence is compared; a change re-applies at once. */
  const val POLL_MS = 2_000L

  @Volatile private var toggles: EntryToggle? = null
  @Volatile private var lastSeq = Long.MIN_VALUE
  private var poller: ScheduledExecutorService? = null

  override fun install(context: Context) {
    val app = context.applicationContext
    val toggle = EntryToggle(PackageManagerComponents(app), FusionHost.policy)
    toggles = toggle
    FusionSeams.installAgent("entry", EntryAgent(toggle))
    // One thread: applies are serialized, and each one reads the policy when it runs, so any burst of flips
    // converges on the last table (contract ① "连续翻转 20 次后的最终状态").
    val thread = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fusion-entry-toggle").apply { isDaemon = true } }
    poller = thread
    thread.scheduleWithFixedDelay({
      try {
        val seq = toggle.tableSeq()
        if (seq != lastSeq) {
          lastSeq = seq
          toggle.apply()
        }
      } catch (error: Exception) {
        Log.w(TAG, "entry toggle failed", error)
      }
    }, 0, POLL_MS, TimeUnit.MILLISECONDS)
    ShareIntake.sweepStale(app.cacheDir, System.currentTimeMillis())
  }

  /** The toggles once installed (the Agent port and tests). */
  internal fun toggles(): EntryToggle? = toggles

  /** Unit tests only. */
  internal fun resetForTest() {
    poller?.shutdownNow()
    poller = null
    toggles = null
    lastSeq = Long.MIN_VALUE
  }
}

/**
 * The two entry components against `fusion.entry.params`. Pure apart from [Components], so the policy → component
 * rule is a JVM test (EntryToggleTest).
 */
class EntryToggle(private val components: Components, private val policy: FusionPolicy) {
  /** The package manager's view of a component: true / false when set, null when it is the manifest default. */
  interface Components {
    fun enabled(component: String): Boolean?
    fun set(component: String, enabled: Boolean)
  }

  data class Wanted(val processText: Boolean, val share: Boolean)

  fun wanted(): Wanted {
    val params = policy.params(FusionPolicy.ENTRY_PARAMS)
    return Wanted(params.bool("processText"), params.bool("share"))
  }

  fun tableSeq(): Long = policy.params(FusionPolicy.ENTRY_PARAMS).tableSeq()

  /** Applies the policy now; returns the components it changed. Manifest default for both is disabled. */
  @Synchronized
  fun apply(): List<Pair<String, Boolean>> {
    val wanted = wanted()
    val changes = plan(wanted) { components.enabled(it) ?: false }
    for ((component, enabled) in changes) components.set(component, enabled)
    return changes
  }

  /** What the system has now (`fusion/state` entry: what the user can reach). */
  fun current(): Wanted = Wanted(components.enabled(PROCESS_TEXT) ?: false, components.enabled(SHARE) ?: false)

  companion object {
    const val PROCESS_TEXT = "org.agentos.agent.home.fusion.entry.FusionProcessTextActivity"
    const val SHARE = "org.agentos.agent.home.fusion.entry.FusionShareActivity"

    /** The components whose state differs from [wanted], with the state they should get. */
    fun plan(wanted: Wanted, isEnabled: (String) -> Boolean): List<Pair<String, Boolean>> =
      listOf(PROCESS_TEXT to wanted.processText, SHARE to wanted.share).filter { (component, on) -> isEnabled(component) != on }
  }
}

/** [EntryToggle.Components] over the PackageManager (no kill, no restart of this app). */
internal class PackageManagerComponents(private val context: Context) : EntryToggle.Components {
  override fun enabled(component: String): Boolean? =
    when (context.packageManager.getComponentEnabledSetting(ComponentName(context.packageName, component))) {
      PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
      PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> null
      else -> false
    }

  override fun set(component: String, enabled: Boolean) {
    context.packageManager.setComponentEnabledSetting(
      ComponentName(context.packageName, component),
      if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
      PackageManager.DONT_KILL_APP,
    )
  }
}
