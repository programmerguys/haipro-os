// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.taku.island

import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * SystemUI never waits for the program host. A single in-flight request and one replaceable
 * successor provide back pressure. Withdrawals have an independent worker so a stalled evaluation
 * cannot hold a previous user's inputs. No pointer to a Notification or View crosses this boundary.
 */
internal class IslandOrderClient(
    private val context: Context,
    private val main: Handler,
    private val changed: () -> Unit,
    private val touching: () -> Boolean,
) {
    private val session = Binder()
    private val queries = worker("IslandOrder")
    private val releases = worker("IslandOrderRelease")
    private var observing = false // owned by the query worker
    private val invalidations = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (frame.isNotEmpty()) schedule()
        }
    }

    // Main-thread state. Only sequence is also checked by workers before sending a request.
    @Volatile private var sequence = 0L
    private var frame = emptyList<IslandOrder.Row>()
    private var applied: IslandOrder.Decision? = null
    private var pending: Runnable? = null
    private var timeout: Runnable? = null

    /** Reoffering an unchanged frame (including a clock tick) is free of IPC. */
    fun update(value: List<IslandOrder.Row>) {
        if (frame == value) return
        frame = value
        applied = null
        schedule()
    }

    fun decision(value: List<IslandOrder.Row>): IslandOrder.Decision? =
        applied?.takeIf { value.isNotEmpty() && frame == value }

    fun gestureFinished() {
        if (!touching()) pending?.run()
    }

    private fun schedule() {
        val request = frame
        val serial = ++sequence
        pending = null
        timeout?.let(main::removeCallbacks)
        timeout = null
        if (request.isEmpty()) {
            release(serial)
            return
        }
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        timeout = Runnable {
            if (serial == sequence) {
                finish(serial, null)
                release(serial)
            }
        }.also { main.postDelayed(it, TIMEOUT_MS) }
        queries.execute {
            val response = try {
                if (serial == sequence && SystemClock.elapsedRealtime() < deadline && trusted()) {
                    if (!observing) {
                        context.contentResolver.registerContentObserver(DECISIONS, false, invalidations)
                        observing = true
                    }
                    if (serial == sequence && SystemClock.elapsedRealtime() < deadline)
                        IslandOrder.decode(exchange("invokeIsland", serial, request), request.size)
                    else null
                } else null
            } catch (_: Exception) { null }
            main.post {
                if (serial == sequence && timeout != null) {
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        finish(serial, null)
                        release(serial)
                    } else finish(serial, response)
                }
            }
        }
    }

    private fun finish(serial: Long, decision: IslandOrder.Decision?) {
        timeout?.let(main::removeCallbacks)
        timeout = null
        val commit = Runnable {
            pending = null
            if (serial == sequence && applied != decision) {
                applied = decision
                changed() // Re-capture the actual eligibility and expiry before rendering.
            }
        }
        if (touching()) pending = commit else commit.run()
    }

    private fun release(serial: Long) {
        releases.execute {
            try {
                if (trusted()) exchange("withdrawIsland", serial, emptyList())
            } catch (_: Exception) { /* Native ordering is already in force. */ }
        }
    }

    private fun trusted(): Boolean {
        val pm = context.packageManager
        val provider = pm.resolveContentProvider(AUTHORITY, 0) ?: return false
        val app = provider.applicationInfo ?: return false
        return provider.enabled && provider.exported && app.enabled &&
            provider.authority == AUTHORITY && provider.packageName == PACKAGE &&
            provider.name == "$PACKAGE.home.SystemCodeProvider" && app.packageName == PACKAGE &&
            app.uid in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID &&
            pm.getPackagesForUid(app.uid)?.singleOrNull() == PACKAGE &&
            pm.checkSignatures("android", PACKAGE) == PackageManager.SIGNATURE_MATCH
    }

    private fun exchange(method: String, serial: Long, rows: List<IslandOrder.Row>): String? {
        val text = IslandOrder.encode(rows)
        if (text.toByteArray().size > IslandOrder.LIMIT) return null
        val extras = Bundle().apply {
            putBinder("session", session)
            putLong("sequence", serial)
        }
        // A provider crash may end this request, never the status bar process.
        return context.contentResolver.acquireUnstableContentProviderClient(PROVIDER)?.use {
            val result = it.call(method, text, extras) ?: return@use null
            if (result.size() == 1) result.getString("result") else null
        }
    }

    private companion object {
        const val PACKAGE = "org.agentos.agent"
        const val AUTHORITY = "$PACKAGE.systemcode"
        const val TIMEOUT_MS = 750L
        val PROVIDER: Uri = Uri.parse("content://$AUTHORITY")
        val DECISIONS: Uri = Uri.parse("content://$AUTHORITY/decisions/" + IslandOrder.TARGET)

        fun worker(name: String) = ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(1),
            { task -> Thread(task, name).apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy()
        ).apply { allowCoreThreadTimeOut(true) }
    }
}
