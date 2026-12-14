// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.Process
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

// The production client is compiled against the SDK. Only this JVM substitutes the Binder transport.
fun main() {
    val owner = Thread.currentThread()
    val thread = UUID.randomUUID().toString()
    val request = JSONObject().put("threadId", thread).put("requestId", UUID.randomUUID().toString())
        .put("action", "sendMessage").put("text", "bounded")
        .put("options", JSONObject().put("responseStyle", "concise"))
    val prefs = MemoryPreferences()
    check(prefs.edit().putString(MainThread.KEY, thread).putString("modelConnectionMode", "agy_acp").commit())
    val c = Context()
    val peer = c.contentResolver
    fun decision() = LiveAgyContext.prepare(c, prefs, request)
    val valid = JSONObject().put("ok", true).put("result", JSONObject().put("revision","1".repeat(64))
        .put("style","detailed")).toString()
    fun reply() = Bundle().apply { putString("result",valid) }
    peer.reply = { arg ->
        check(Thread.currentThread() !== owner && Binder.cleared())
        val input = JSONObject(arg)
        check(input.length()==2 && input.getString("prompt")=="bounded" && input.getString("style")=="concise")
        reply()
    }
    Looper.onMain = true
    check(decision()==null)
    Looper.onMain = false
    Process.uid = 2000
    check(decision()==null)
    Process.uid = 1000
    c.packageManager.signed = false
    check(decision()==null)
    c.packageManager.signed = true
    c.packageManager.packages = arrayOf("org.agentos.agent", "another")
    check(decision()==null)
    c.packageManager.packages = arrayOf("org.agentos.agent")
    check(peer.calls.get()==0)
    check(decision()?.style=="detailed")
    peer.reply = { throw SecurityException() }
    check(decision()==null)
    peer.reply = { reply().apply { putLong("extra",0) } }
    check(decision()==null)
    val done = CountDownLatch(1)
    peer.reply = {
        try { Thread.sleep(3000) } catch (_: InterruptedException) { /* Return too late. */ }
        finally { done.countDown() }
        reply()
    }
    val start = System.nanoTime()
    check(decision()==null)
    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)
    check(elapsed in 600..2000) { "expected optional request timeout, got $elapsed ms" }
    check(done.await(1, TimeUnit.SECONDS))
    peer.reply = { reply() }
    check(decision()?.style=="detailed")
    check(peer.calls.get()==5 && peer.releases.get()==peer.calls.get())
    check(Binder.clears.get()==Binder.restores.get())
    println("PASS AgyContextTransportTest: identity, trust, worker dispatch, timeout, recovery, released clients")
}
