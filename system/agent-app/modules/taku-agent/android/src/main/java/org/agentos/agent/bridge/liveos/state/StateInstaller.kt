// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.state

import android.app.Application
import android.util.Log
import com.haipro.live.state.AgentCells
import java.io.File
import java.util.concurrent.Executors
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime
import org.agentos.agent.bridge.liveos.LiveOsHost

/**
 * PR B1's Live-OS installer (listed in LiveOsHost.INSTALLERS): registers `state.put|get|remove|keys|dump`
 * ([StateCalls]) over TakuAgent's StateCells store ([AgentStateStore]) and opens that store off the main thread.
 *
 * Runs whether hot bundles are on or not: the restore contract is about any change of generation (hot cut,
 * rollback, APK swap, process death), not only hot cuts. After opening, values past their TTL
 * (spec/live-state/cells.json) are swept once.
 */
object StateInstaller : LiveOsHost.Installer {
  private const val TAG = "LiveOsState"
  val CALLS = listOf("state.put", "state.get", "state.remove", "state.keys", "state.dump")

  override fun install(application: Application) {
    // Resolved here, on the caller's thread: a process without a files directory installs nothing.
    val filesDir: File = application.filesDir ?: throw IllegalStateException("no files directory")
    val background = Executors.newSingleThreadExecutor { Thread(it, "liveos-state").apply { isDaemon = true } }
    val watch = TrialWatch({ HotBundleRuntime.statusJson() }, System::currentTimeMillis, background, (System.currentTimeMillis() / 1000L).toInt())
    register(StateCalls { AgentStateStore.cells() })
    background.execute {
      try {
        val cells = AgentStateStore.open(filesDir, watch)
        watch.refreshNow()
        val swept = cells.sweep(AgentCells::ttlFor)
        val log = cells.log()
        Log.i(TAG, "live_state/agent.kv open: ${log.usedBytes()}/${log.capacity()} bytes, dropped ${log.droppedOnOpen()}, swept $swept, parked ${cells.parkedCount()}")
      } catch (e: Throwable) {
        Log.w(TAG, "live_state/agent.kv unavailable", e)
      }
    }
  }

  internal fun register(calls: StateCalls) {
    LiveOsHost.register("state.put") { calls.put(it) }
    LiveOsHost.register("state.get") { calls.get(it) }
    LiveOsHost.register("state.remove") { calls.remove(it) }
    LiveOsHost.register("state.keys") { calls.keys(it) }
    LiveOsHost.register("state.dump") { calls.dump(it) }
  }
}
