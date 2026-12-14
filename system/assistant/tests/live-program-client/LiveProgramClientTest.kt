// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

private const val TARGET = "assistant.threadOrder"
private const val TOKEN = "78901120-b687-4757-a1de-380fd3303625"
private var checks = 0

private fun verify(ok: Boolean, label: String) {
    check(ok) { label }
    checks++
}

private fun facts(count: Int = 2): JSONObject {
    val items = JSONArray()
    repeat(count) { i ->
        items.put(JSONObject().put("id", i).put("createdAt", 100L).put("updatedAt", 200L)
            .put("active", false).put("unread", true).put("main", i == 0))
    }
    return JSONObject().put("items", items)
}

private fun answer() = JSONObject().put("ok", true).put("result",
    JSONObject().put("revision", "a".repeat(64)).put("activation", TOKEN)
        .put("output", JSONObject().put("order", JSONArray().put(1).put(0))))

private fun envelope(text: String) = Bundle().apply { putString("result", text) }
private fun Context.request(input: JSONObject = facts(), target: String = TARGET) =
    LiveProgramClient.invoke(this, target, input)

private fun identity() {
    val c = Context()
    c.contentResolver.reply = { payload ->
        val body = JSONObject(payload)
        check(body.length() == 2 && body.getString("target") == TARGET)
        check(body.getJSONObject("facts").similar(facts()))
        envelope(answer().toString())
    }
    verify(c.request()?.similar(answer().getJSONObject("result")) == true, "response and payload")
    val session = c.contentResolver.token
    verify(session != null && c.request() != null && c.contentResolver.token === session, "one process binder")
    Process.uid = 10047
    verify(c.request() == null, "app caller")
    Process.uid = 1000
    c.packageName = "another.shared.uid.app"
    verify(c.request() == null, "different caller package")
    c.packageName = "org.agentos.assistant"
    Looper.onMain = true
    verify(c.request() == null, "main thread")
    Looper.onMain = false
    verify(c.request(target = "agy.skillHint") == null, "other target")
    verify(c.request(facts(0)) == null && c.request(facts(129)) == null, "out of bounds")
    verify(c.request(facts().put("text", "extra")) == null, "extra input")
    for ((field,value) in listOf("id" to 1, "text" to "extra", "unread" to 1, "active" to "true",
                                 "updatedAt" to 4.5, "createdAt" to -1, "updatedAt" to 100_000_000_000L)) {
        val input = facts()
        input.getJSONArray("items").getJSONObject(0).put(field, value)
        verify(c.request(input) == null, field)
    }
    verify(c.contentResolver.calls.get() == 2, "no unauthorized call")
    val badProviders = listOf<PackageManager.() -> Unit>(
        { info = null }, { denied = true }, { packages = null }, { packages = arrayOf("other") },
        { packages = arrayOf("org.agentos.agent", "shared") }, { signed = false },
        { info!!.name = "other" }, { info!!.authority = "another" }, { info!!.packageName = "other" },
        { info!!.grantUriPermissions = true }, { info!!.readPermission = "other" },
        { info!!.writePermission = "other" }, { info!!.exported = false }, { info!!.enabled = false },
        { info!!.applicationInfo = null }, { info!!.applicationInfo!!.packageName = "other" },
        { info!!.applicationInfo!!.uid = 110279 }, { info!!.applicationInfo!!.uid = 1000 },
        { info!!.applicationInfo!!.enabled = false })
    for (bad in badProviders) {
        val app = Context()
        bad(app.packageManager)
        verify(app.request() == null, "reject a substituted provider")
        LiveProgramClient.withdraw(app, TARGET)
        verify(app.contentResolver.calls.get() == 0, "cannot invoke or withdraw on a substituted provider")
    }
}

private fun withdrawal() {
    val c = Context()
    val peer = c.contentResolver
    peer.reply = { envelope(answer().toString()) }
    val earlier = LiveProgramClient.begin()
    val later = LiveProgramClient.begin()
    verify(earlier > 0 && later > earlier, "serial numbers allocated before directory reads")
    verify(LiveProgramClient.invoke(c,TARGET,facts(),later) != null, "newer read first")
    verify(peer.methodName == "invokeOwner" && peer.sequence == later, "invocation number preserved")
    val token = peer.token
    LiveProgramClient.withdraw(c,TARGET,later)
    verify(peer.methodName == "withdrawOwner" && peer.sequence == later, "withdraw same read")
    verify(peer.token === token && token != null, "same lease owner")
    val body = JSONObject(checkNotNull(peer.payload))
    verify(body.length() == 1 && body.getString("target") == TARGET, "withdrawal omits row facts")
    LiveProgramClient.invoke(c,TARGET,facts(),earlier)
    verify(peer.methodName == "invokeOwner" && peer.sequence == earlier, "delayed read not restamped as current")
    peer.reply = { null }
    LiveProgramClient.withdraw(c,TARGET)
    verify(peer.methodName == "withdrawOwner" && peer.sequence > later, "independent withdrawal")
    val calls = peer.calls.get()
    LiveProgramClient.withdraw(c, "other")
    LiveProgramClient.withdraw(c, TARGET, 0L)
    LiveProgramClient.withdraw(c, TARGET, Long.MAX_VALUE)
    Process.uid = 11111
    LiveProgramClient.withdraw(c, TARGET)
    Process.uid = 1000
    verify(peer.calls.get() == calls, "refuse invalid and unauthorized withdrawals before dispatch")
    peer.reply = { throw SecurityException() }
    LiveProgramClient.withdraw(c, TARGET)
    verify(peer.calls.get() == calls + 1, "withdrawal errors do not retry")
    val tokens = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    List(4) { thread { repeat(64) { tokens += LiveProgramClient.begin() } } }.forEach { it.join() }
    verify(tokens.size == 256 && tokens.min() > later, "concurrent read tickets are unique")
}

private fun malformed() {
    val c = Context()
    val good = answer().toString()
    val inputs = listOf("", "[]", good + "{}", good + "\u0000", good + " ".repeat(32768),
        good + "中".repeat(11000), good + "\ud800", good.replace("true", "\"true\""),
        good.replace("true", "false"), good.replace(TOKEN, "x"), good.replace("a".repeat(64), "B".repeat(64)),
        answer().put("extra", true).toString(),
        answer().apply { getJSONObject("result").put("extra", true) }.toString(),
        answer().apply { getJSONObject("result").getJSONObject("output").put("extra", true) }.toString())
    for (bad in inputs + listOf("[1]", "[1,0,2]", "[1,1]", "[0,-1]", "[0,2]", "[1,\"0\"]", "[1.5,0]")
        .map { good.replace("[1,0]", it) }) {
        c.contentResolver.reply = { envelope(bad) }
        verify(c.request() == null, "invalid reply")
    }
    c.contentResolver.reply = { envelope(good).apply { putString("unknown","x") } }
    verify(c.request() == null, "invalid bundle")
    c.contentResolver.reply = { throw SecurityException() }
    verify(c.request() == null, "revoked access")
    c.contentResolver.reply = { null }
    verify(c.request() == null, "null reply")
    c.contentResolver.reply = { envelope(good) }
    verify(c.request() != null, "transport recovers")
}

private fun deadlines() {
    val c = Context()
    val started = CountDownLatch(2)
    val release = CountDownLatch(1)
    val done = CountDownLatch(2)
    c.contentResolver.reply = {
        started.countDown()
        // Simulate a transaction that does not react to the caller cancelling its Future.
        while (true) {
            try { check(release.await(5, TimeUnit.SECONDS)); break } catch (_: InterruptedException) {}
        }
        done.countDown()
        envelope(answer().toString())
    }
    val callers = List(2) { FutureTask { c.request() } }
    try {
        val threads = callers.map { task -> thread { task.run() } }
        verify(started.await(1, TimeUnit.SECONDS), "two calls entered")
        verify(c.request() == null && c.contentResolver.calls.get() == 2, "saturation does not enqueue")
        c.contentResolver.reply = { null }
        LiveProgramClient.withdraw(c,TARGET)
        verify(c.contentResolver.calls.get() == 3 && c.contentResolver.methodName == "withdrawOwner",
            "a saturated evaluator cannot block the later invalidation")
        threads.first().interrupt()
        verify(callers.first().get(300, TimeUnit.MILLISECONDS) == null, "caller interruption")
        verify(callers.last().get(1500, TimeUnit.MILLISECONDS) == null, "deadline")
        verify(c.contentResolver.calls.get() == 3, "late callers cannot displace a newer invalidation")
    } finally { release.countDown() }
    verify(done.await(1, TimeUnit.SECONDS), "all calls returned")
    val deadline = System.nanoTime() + 1_000_000_000L
    while (Binder.clears.get() != Binder.restores.get() && System.nanoTime() < deadline) Thread.sleep(5)
    verify(Binder.clears.get() == Binder.restores.get(), "identity restored on every worker exit")
}

fun main() {
    identity()
    withdrawal()
    malformed()
    deadlines()
    println("LiveProgramClientTest: $checks checks passed (host Android fixtures)")
}
