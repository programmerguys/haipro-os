/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.app.Application
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.haipro.live.state.StateCells
import com.haipro.live.state.StateLog
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * SystemUI's externalized state (Live-OS spec §3.5): the island's selection, open card, hidden items and alert
 * cooldowns, and the lock screen's folded cards and AI runs, in
 * `/data/user_de/0/com.android.systemui/files/live_state/systemui.kv`, so a SystemUI warm cut (A4) or a crash
 * restart picks them up again. The cells and their rules are [IslandStateCells]; this object owns the file and its
 * one thread.
 *
 * Threads: every read and write runs on the `island-live-state` thread, in submission order, so SystemUI's main
 * thread never touches the file. [install] opens the store and publishes one [Snapshot] to every [whenLoaded]
 * listener (on that thread; listeners post to their own). Writes issued before the store is open queue behind the
 * open; if it fails they are dropped and SystemUI behaves as before C1 (nothing restored).
 *
 * The store is never in a trial: a SystemUI generation's cells are all version 1 and need no downgrade (spec §3.3
 * rule 1 applies from the first version-2 cell on). The epoch is the process id, which tells generations apart.
 */
object IslandLiveState {
    private const val TAG = "IslandLiveState"

    /** What the previous SystemUI process left, read once at start-up. */
    data class Snapshot(
        val openedAtElapsed: Long,
        val selection: IslandStateCells.Selection?,
        val expanded: IslandStateCells.Expanded?,
        val hidden: Set<String>,
        val alerts: Map<String, Long>,
        val folded: Set<String>,
        val aiRuns: List<Map<String, Any?>>,
        /** FM-C1: the lit Fusion line still lit when the previous process ended, or null. */
        val lit: IslandStateCells.Lit? = null,
    ) {
        /** Saved selection and cards wait this long for their activity to come back. */
        fun restoring(nowElapsed: Long) = nowElapsed - openedAtElapsed < IslandStateCells.RESTORE_WINDOW_MS
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "island-live-state").apply { isDaemon = true }
    }
    @Volatile private var cells: IslandStateCells? = null
    private var installed = false
    private var snapshot: Snapshot? = null
    private val listeners = mutableListOf<(Snapshot) -> Unit>()

    /** Opens the store (idempotent). [boot] is `Settings.Global.BOOT_COUNT`, which scopes the alert cooldowns. */
    @Synchronized
    fun install(context: Context, boot: Int) {
        if (installed) return
        installed = true
        if (Application.getProcessName() != context.packageName) return
        val files = context.createDeviceProtectedStorageContext().filesDir
        executor.execute {
            val loaded = try {
                val log = StateLog(File(files, IslandStateCells.FILE), StateLog.INITIAL_CAPACITY)
                val store = IslandStateCells(StateCells(log, IslandStateCells.UNIT, Process.myPid(),
                    { System.currentTimeMillis() }, { false }))
                store.sweep()
                cells = store
                val now = SystemClock.elapsedRealtime()
                Snapshot(now, store.selection(), store.expanded(), store.hidden(System.currentTimeMillis()),
                    store.alerts(boot.toLong(), now), store.folded(), store.aiRuns(), store.lit(System.currentTimeMillis()))
            } catch (t: Throwable) {
                if (t is VirtualMachineError) throw t
                Log.w(TAG, "live state unavailable; nothing is restored after a restart", t)
                Snapshot(SystemClock.elapsedRealtime(), null, null, emptySet(), emptyMap(), emptySet(), emptyList())
            }
            val waiting = synchronized(this) {
                snapshot = loaded
                listeners.toList().also { listeners.clear() }
            }
            waiting.forEach { deliver(it, loaded) }
        }
    }

    /** Calls [listener] once with the start-up snapshot (on the state thread), now if it is already loaded. */
    fun whenLoaded(listener: (Snapshot) -> Unit) {
        val ready = synchronized(this) { snapshot ?: run { listeners.add(listener); null } }
        if (ready != null) executor.execute { deliver(listener, ready) }
    }

    private fun deliver(listener: (Snapshot) -> Unit, value: Snapshot) {
        try {
            listener(value)
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            Log.w(TAG, "live state listener failed", t)
        }
    }

    private fun write(what: String, block: (IslandStateCells) -> Unit) {
        executor.execute {
            val store = cells ?: return@execute
            try {
                block(store)
            } catch (t: Throwable) {
                if (t is VirtualMachineError) throw t
                Log.w(TAG, "live state $what failed", t)
            }
        }
    }

    /** [explicit]: the user (or an Agent) chose it; an automatic head of the order is saved as not explicit. */
    fun saveSelection(key: String?, explicit: Boolean) = write("selection") {
        if (key == null) it.clearSelection() else it.saveSelection(key, explicit)
    }

    fun saveExpanded(key: String, seq: Long) = write("expanded") { it.saveExpanded(key, seq) }

    fun clearExpanded() = write("expanded") { it.clearExpanded() }

    fun hide(key: String, untilWallMs: Long) = write("hidden") { it.hide(key, untilWallMs) }

    fun unhide(key: String) = write("hidden") { it.unhide(key) }

    /** After the restore window: hidden keys of notifications that did not come back are forgotten. */
    fun retainHidden(keys: Set<String>) = write("hidden") { it.retainHidden(keys) }

    fun saveAlerts(boot: Int, at: Map<String, Long>) = write("alerts") { it.saveAlerts(boot.toLong(), at) }

    fun saveFolded(keys: Collection<String>) {
        val copy = keys.toList()
        write("folded") { it.saveFolded(copy) }
    }

    fun saveAiRuns(runs: List<Map<String, Any?>>) = write("ai-runs") { it.saveAiRuns(runs) }

    /** FM-C1: activity [key]'s Fusion line lit at [sinceWallMs], dark at [untilWallMs]. */
    fun saveLit(key: String, sinceWallMs: Long, untilWallMs: Long) = write("fusion-lit") { it.saveLit(key, sinceWallMs, untilWallMs) }

    fun clearLit() = write("fusion-lit") { it.clearLit() }
}
