// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.state

import com.haipro.live.state.AgentCells
import com.haipro.live.state.StateCells
import com.haipro.live.state.StateException
import com.haipro.live.state.StateLog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TakuAgent's one StateCells store, `<files>/live_state/agent.kv` (spec §3.4), shared by the JS calls
 * ([StateInstaller]) and native cells (Home's pager page). One writer per file: everything in this process goes
 * through [cells]. The file is opened on a background thread at process start; a caller that arrives first waits
 * up to [timeoutMs] and then gets `STATE_NOT_READY` (JS) or null (native), never a blocked main thread for long.
 *
 * `hot_cut/state.kv` (HotCutStateSnapshot: drafts and scroll anchors) stays where it is and is not opened here.
 */
object AgentStateStore {
  const val NOT_READY = "STATE_NOT_READY"
  @Volatile private var store: StateCells? = null
  @Volatile private var failure: Throwable? = null
  private var ready = CountDownLatch(1)
  @Volatile var trialWatch: TrialWatch? = null
    private set

  /** Opens the store (idempotent per process). Runs on the caller's thread; [StateInstaller] calls it off main. */
  @Synchronized
  fun open(filesDir: File, watch: TrialWatch, clock: () -> Long = System::currentTimeMillis): StateCells {
    store?.let { return it }
    try {
      val log = StateLog(File(filesDir, AgentCells.FILE), StateLog.INITIAL_CAPACITY)
      val cells = StateCells(log, AgentCells.UNIT, { watch.epoch }, { clock() }, watch)
      trialWatch = watch
      store = cells
      return cells
    } catch (e: Throwable) {
      failure = e
      throw e
    } finally {
      ready.countDown()
    }
  }

  /** The store, waiting up to [timeoutMs] for it to open; null if it is not open (or failed to). */
  fun cellsOrNull(timeoutMs: Long = 0): StateCells? {
    store?.let { return it }
    if (timeoutMs > 0) ready.await(timeoutMs, TimeUnit.MILLISECONDS)
    return store
  }

  /** For the JS calls: the store, or `STATE_NOT_READY` / `STATE_IO`. */
  fun cells(timeoutMs: Long = 250): StateCells =
    cellsOrNull(timeoutMs) ?: throw StateException(if (failure != null) StateException.IO else NOT_READY)

  /** Unit tests only. */
  @Synchronized
  internal fun resetForTest() {
    store?.log()?.close()
    store = null
    failure = null
    trialWatch = null
    ready = CountDownLatch(1)
  }
}
