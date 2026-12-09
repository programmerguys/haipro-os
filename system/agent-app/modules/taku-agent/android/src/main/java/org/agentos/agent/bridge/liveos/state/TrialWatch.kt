// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.state

import com.haipro.live.state.StateCells
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Whether the JS generation running now is still in its hot-bundle trial, for StateCells' trial-time downgrades
 * (spec §3.3 rule 2). The source of truth is the slot state behind `HotBundleRuntime.statusJson()`
 * (`state.status == "TRIAL"`), which reads a file, so it is never read on the caller's thread: [inTrial]
 * answers from a cache and asks for a refresh in the background when the cache is older than [REFRESH_MS].
 *
 * Conservative by construction: a cache older than [STALE_MS] (never refreshed, or the refresh is stuck)
 * answers "in trial". A trial-time write is a previous-version write, which both generations can read, so
 * erring that way costs nothing; erring the other way could strand the user's input after a rollback.
 *
 * The same refresh tracks the generation's epoch: the launch time (seconds) of the plan React Native runs.
 */
class TrialWatch(
  private val status: () -> String?,
  private val clock: () -> Long,
  private val background: Executor,
  fallbackEpoch: Int,
) : StateCells.TrialProbe {
  @Volatile private var trial = false
  @Volatile private var refreshedAt = Long.MIN_VALUE / 2
  @Volatile var epoch: Int = fallbackEpoch
    private set
  private val refreshing = AtomicBoolean(false)

  override fun inTrial(): Boolean {
    if (clock() - refreshedAt <= REFRESH_MS) return trial
    requestRefresh()
    return true
  }

  fun requestRefresh() {
    if (!refreshing.compareAndSet(false, true)) return
    try {
      background.execute { try { refreshNow() } finally { refreshing.set(false) } }
    } catch (e: RuntimeException) {
      refreshing.set(false)
    }
  }

  /** Reads the slot state now (background threads and tests only). */
  fun refreshNow() {
    val json = try { status()?.let(::JSONObject) } catch (_: Exception) { null }
    // Hot bundles off ({"enabled":false}): the APK's JS never has a trial.
    trial = json?.optJSONObject("state")?.optString("status") == "TRIAL"
    val launchAt = json?.optJSONObject("plan")?.optLong("launchAt", 0L) ?: 0L
    if (launchAt > 0) epoch = (launchAt / 1000L).toInt()
    refreshedAt = clock()
  }

  companion object {
    const val REFRESH_MS = 250L
  }
}
