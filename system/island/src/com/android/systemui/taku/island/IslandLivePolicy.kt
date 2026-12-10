/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.app.Application
import android.content.Context
import android.os.FileObserver
import android.os.Process
import android.util.Log
import com.haipro.live.policy.PolicyHost
import com.haipro.live.shell.ShellLivePolicy
import com.haipro.live.shell.ShellPolicyDirectory
import java.io.File
import org.json.JSONObject

/**
 * SystemUI's policy host (Live-OS spec §1.5, §5.10; host id `systemui`): one [PolicyHost] over
 * `/data/user_de/0/com.android.systemui/files/live_policy/`, the directory LivePolicyBus (A3) delivers to.
 *
 * Ports: `systemui.island.lock-exposure`, `.open-while-locked`, `.action-while-locked`, `.source-category`
 * (decision tables, read by [IslandLockScreenPolicy] and [IslandSourcePolicy]), `systemui.island.access`
 * ([IslandAccessPolicy]'s method lists), `systemui.lockscreen.params` (TakuLockscreenPolicy) and
 * `systemui.island.fusion.params` ([IslandFusionParams], FM-C1). Callers hold
 * [ShellLivePolicy.Port]s; until [install] has run they read the built-in tables, which are the rules SystemUI had
 * in code. A table the bus renames in applies at once, no SystemUI restart; deleting it returns to the built-in.
 *
 * [install] runs from [IslandStartable] on SystemUI's main thread and moves all file work to the policy thread.
 * Any failure leaves SystemUI on its built-in tables.
 */
object IslandLivePolicy {
    const val HOST_ID = "systemui"
    const val DIRECTORY = "live_policy"
    private const val TAG = "IslandLivePolicy"

    @Volatile private var directory: ShellPolicyDirectory? = null
    /** Kept referenced: a collected FileObserver stops watching. */
    @Volatile private var observer: FileObserver? = null

    @Synchronized
    fun install(context: Context) {
        if (directory != null) return
        try {
            // One host per directory: only SystemUI's main process watches and writes it.
            if (Application.getProcessName() != context.packageName) return
            // SystemUI defaults to device-protected storage; say so, so the bus's path is exact on every build.
            val files = context.createDeviceProtectedStorageContext().filesDir
            val dir = ShellPolicyDirectory(File(files, DIRECTORY)) { Log.i(TAG, it) }
            directory = dir
            dir.execute {
                try {
                    dir.prepare()
                    val host = PolicyHost(HOST_ID, dir, Process.myPid().toLong())
                    // Watch first, then register: a table renamed in while a port registers is either read by
                    // register() or delivered by the observer afterwards (onFileEvent waits for the host lock).
                    observer = dir.watch { host.onFileEvent(it) }
                    ShellLivePolicy.attach(host)
                } catch (t: Throwable) {
                    if (t is VirtualMachineError) throw t
                    Log.w(TAG, "live policy unavailable; built-in tables only", t)
                }
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            Log.w(TAG, "live policy unavailable; built-in tables only", t)
        }
    }

    /** For `cmd statusbar island state`: where each SystemUI port's table comes from. */
    fun state(): JSONObject {
        val out = JSONObject().put("host", HOST_ID).put("attached", ShellLivePolicy.host() != null)
        val ports = JSONObject()
        for (id in PORTS) {
            val port = ShellLivePolicy.port(id)
            val table = port.slot().current()
            ports.put(id, JSONObject().put("source", port.source()).put("seq", table.seq).put("digest", table.digest))
        }
        return out.put("ports", ports)
    }

    val PORTS = listOf(
        "systemui.island.lock-exposure", "systemui.island.open-while-locked", "systemui.island.action-while-locked",
        "systemui.island.source-category", "systemui.island.access", "systemui.lockscreen.params",
        IslandFusionParams.PORT,
    )
}
