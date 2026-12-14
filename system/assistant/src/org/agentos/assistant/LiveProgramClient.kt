// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.Process
import java.util.concurrent.ExecutionException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** A bounded, optional decision. Ordering never changes the canonical thread collection. */
internal object LiveProgramClient {
    private const val TARGET = "assistant.threadOrder"
    private const val PACKAGE = "org.agentos.agent"
    private const val AUTHORITY = "$PACKAGE.systemcode"
    private const val LIMIT = 32768
    private val uri = Uri.parse("content://$AUTHORITY")
    private val session = Binder()
    private val reads = AtomicLong()
    private val revision = Regex("[0-9a-f]{64}")
    private val activation = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    // Stalled Binder transactions may outlive cancellation. No queuing behind those calls,
    // no retries, and no growth under a stream of refreshes.
    private val workers = ThreadPoolExecutor(0, 2, 15, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, "AssistantThreadOrder").apply { isDaemon = true } })
    // A full evaluation pool must never swallow a withdrawal. One independent worker and
    // at most one pending tombstone. A later ticket subsumes all older invalidations.
    private val withdrawals = ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "AssistantThreadRelease").apply { isDaemon = true } })
        .apply { allowCoreThreadTimeOut(true) }
    private var lastWithdrawal = 0L

    @Synchronized private fun release(context: Context, sequence: Long): Future<*>? {
        if (sequence <= lastWithdrawal) return null
        lastWithdrawal = sequence
        (withdrawals.queue.poll() as? Future<*>)?.cancel(false)
        return withdrawals.submit {
            val identity = Binder.clearCallingIdentity()
            try {
                if (trusted(context.packageManager)) {
                    val extras = Bundle().apply {
                        putBinder("session", session)
                        putLong("sequence", sequence)
                    }
                    context.contentResolver.call(uri, "withdrawOwner",
                        JSONObject().put("target", TARGET).toString(), extras)
                }
            } finally { Binder.restoreCallingIdentity(identity) }
        }
    }

    /** Issue before the blocking directory read. A withdrawal for that read carries the same
     * number, even if the owner has already received the corresponding facts. */
    fun begin(): Long = reads.incrementAndGet()

    fun invoke(context: Context, target: String, facts: JSONObject, sequence: Long = begin()): JSONObject? =
        exchange(context, target, facts, sequence)

    fun withdraw(context: Context, target: String, sequence: Long = begin()) {
        if (!allowed(context, target, sequence)) return
        try { release(context, sequence)?.get(750, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        catch (_: ExecutionException) { }
        catch (_: CancellationException) { }
        catch (_: TimeoutException) { /* Late invalidation is still useful. */ }
    }

    private fun allowed(context: Context, target: String, sequence: Long) =
        target == TARGET && sequence > 0 && sequence <= reads.get() &&
            Process.myUid() == Process.SYSTEM_UID && context.packageName == "org.agentos.assistant" &&
            !Thread.currentThread().isInterrupted && Looper.myLooper() !== Looper.getMainLooper()

    private fun exchange(context: Context, target: String, facts: JSONObject, sequence: Long): JSONObject? {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(750)
        if (!allowed(context, target, sequence)) return null
        val count = facts.optJSONArray("items")?.length() ?: 0
        if (count !in 1..128) return null
        // Snapshot by value before returning ownership to the caller, including on timeout.
        val payload = try {
            request(facts, count) ?: return null
        } catch (_: Exception) { return null }
        val job = try {
            workers.submit<JSONObject?> {
                val identity = Binder.clearCallingIdentity()
                try {
                    if (expired(end) || !trusted(context.packageManager) || expired(end)) return@submit null
                    val extras = Bundle().apply {
                        putBinder("session", session)
                        putLong("sequence", sequence)
                    }
                    val result = context.contentResolver.call(uri, "invokeOwner", payload, extras) ?: return@submit null
                    if (expired(end) || result.size() != 1) return@submit null
                    response(result.getString("result") ?: return@submit null, count)
                } finally { Binder.restoreCallingIdentity(identity) }
            }
        } catch (_: RejectedExecutionException) { return null }
        return try {
            val answer = job.get(end - System.nanoTime(), TimeUnit.NANOSECONDS)
            if (expired(end)) { release(context, sequence); null } else answer
        } catch (_: InterruptedException) {
            release(context, sequence)
            Thread.currentThread().interrupt()
            null
        } catch (_: TimeoutException) {
            release(context, sequence)
            null
        } catch (_: ExecutionException) {
            null
        } finally { job.cancel(true) }
    }

    private fun expired(end: Long) = Thread.currentThread().isInterrupted || end - System.nanoTime() <= 0

    internal fun trusted(pm: PackageManager): Boolean {
        val provider = pm.resolveContentProvider(AUTHORITY, 0) ?: return false
        val app = provider.applicationInfo ?: return false
        if (!provider.enabled || !provider.exported || !app.enabled || provider.grantUriPermissions ||
            provider.authority != AUTHORITY || provider.name != "$PACKAGE.home.SystemCodeProvider" ||
            provider.packageName != PACKAGE || app.packageName != PACKAGE ||
            provider.readPermission != null || provider.writePermission != null ||
            app.uid !in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID) return false
        return pm.getPackagesForUid(app.uid)?.singleOrNull() == PACKAGE &&
            pm.checkSignatures("android", PACKAGE) == PackageManager.SIGNATURE_MATCH
    }

    private fun request(facts: JSONObject, count: Int): String? {
        if (facts.length() != 1) return null
        val items = facts.getJSONArray("items")
        val copy = JSONArray()
        for (i in 0 until count) {
            val row = items.optJSONObject(i) ?: return null
            if (row.length() != 6 || row.opt("id") != i) return null
            val item = JSONObject().put("id", i)
            for (key in arrayOf("updatedAt", "createdAt")) {
                val value = row.opt(key)
                if ((value !is Long && value !is Int) || (value as Number).toLong() !in 0L..99_999_999_999L) return null
                item.put(key, value)
            }
            for (key in arrayOf("unread", "active", "main")) {
                item.put(key, row.opt(key) as? Boolean ?: return null)
            }
            copy.put(item)
        }
        return JSONObject().put("target", TARGET).put("facts", JSONObject().put("items", copy))
            .toString().takeIf(::bounded)
    }

    private fun bounded(value: String) = value.length in 1..LIMIT && '\u0000' !in value &&
        Charsets.UTF_8.newEncoder().canEncode(value) && value.toByteArray().size <= LIMIT

    private fun response(text: String, count: Int): JSONObject? {
        if (!bounded(text)) return null
        val reader = JSONTokener(text)
        val body = reader.nextValue() as? JSONObject ?: return null
        if (reader.nextClean() != '\u0000' || body.length() != 2 || body.opt("ok") != true) return null
        val answer = body.optJSONObject("result") ?: return null
        if (answer.length() != 3 || !revision.matches(answer.opt("revision") as? String ?: return null) ||
            !activation.matches(answer.opt("activation") as? String ?: return null)) return null
        val output = answer.optJSONObject("output") ?: return null
        val order = output.optJSONArray("order") ?: return null
        if (output.length() != 1 || order.length() != count) return null
        val seen = BooleanArray(count)
        for (i in 0 until count) {
            val id = order.opt(i) as? Int ?: return null
            if (id !in seen.indices || seen[id]) return null
            seen[id] = true
        }
        return answer
    }
}
