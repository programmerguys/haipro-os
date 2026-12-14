// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

object LiveAgyContextTest {
    @JvmStatic fun main(args: Array<String>) {
        val thread = UUID.randomUUID().toString()
        val requestId = UUID.randomUUID().toString()
        val hash = "1".repeat(64)
        val prefs = MemoryPreferences()
        val styleKey = "responseStyle"
        val scoped = ComposerPreferences.key(thread, styleKey)
        fun put(key: String, value: String?) = check(prefs.edit().putString(key, value).commit())
        put(MainThread.KEY, thread)
        put("modelConnectionMode", "agy_acp")
        fun input(text: String = "临时分析") = JSONObject().put("action", "sendMessage")
            .put("text", text).put("requestId", requestId).put("threadId", thread)
            .put("options", JSONObject().put(styleKey, "concise").put("permissionMode", "ask")
                .put("model", "current").put("private", "no"))
        fun valid() = JSONObject().put("ok", true).put("result",
            JSONObject().put("style", "detailed").put("revision", hash))
        var checks = 0
        fun expect(value: Boolean) { check(value); checks++ }
        fun excluded(message: JSONObject = input()) {
            expect(LiveAgyContext.decide(message, prefs) { throw AssertionError("unexpected policy call") } == null)
        }
        for (action in listOf("steer", "continue", "other")) excluded(input().put("action", action))
        for (field in listOf("panelUpdate","background","diningRideKey","pollSendIntentId","steerOf")) {
            excluded(input().put(field, true))
            excluded(input().apply { getJSONObject("options").put(field, true) })
        }
        excluded(input().put("threadId", UUID.randomUUID().toString()))
        excluded(input().put("requestId", "not-an-id"))
        excluded(input().put("options", JSONObject.NULL))
        for (invalid in listOf("  ", "a\u0000b", "\uD800", "你".repeat(1366), "a".repeat(4097))) excluded(input(invalid))
        for (key in listOf(styleKey, scoped)) {
            for (override in listOf("detailed","concise")) { put(key, override); excluded() }
            put(key, null)
        }
        put("modelConnectionMode", "codex"); excluded()
        put("modelConnectionMode", "agy_acp")
        for (bad in listOf(null, "{}", "[]", valid().put("ok", "true").toString(), valid().toString() + "x",
            valid().toString() + "\u0000", "a".repeat(1025), valid().put("prompt","leak").toString(),
            valid().apply { getJSONObject("result").put("style","invalid") }.toString(),
            valid().apply { getJSONObject("result").put("permissionMode","full") }.toString(),
            valid().apply { getJSONObject("result").put("revision","x") }.toString()))
            expect(LiveAgyContext.decide(input(), prefs) { bad } == null)
        expect(LiveAgyContext.decide(input(), prefs) { throw IOException("unavailable") } == null)
        expect(LiveAgyContext.decide(input(), prefs) { throw InterruptedException() } == null)
        expect(Thread.interrupted())
        val request = input("a".repeat(4096))
        val prior = request.toString()
        val options = JSONObject(request.getJSONObject("options").toString()).put("composerRequestId", requestId)
        val decision = checkNotNull(LiveAgyContext.decide(request, prefs) { raw ->
            val facts = JSONObject(raw)
            expect(facts.length()==2 && facts.getString("prompt")==request.getString("text") && facts.getString("style")=="concise")
            valid().toString()
        })
        put(scoped, "concise")
        decision.apply(prefs, thread, options)
        expect(!options.has("liveAgyContext"))
        put(scoped, null)
        decision.apply(prefs, thread, options)
        expect(request.toString()==prior && options.getString(styleKey)=="detailed")
        expect(options.getString("permissionMode")=="ask" && options.getString("model")=="current")
        expect(!prefs.contains(scoped) && !prefs.contains(styleKey))
        val summary = checkNotNull(LiveAgyContext.receipt(options))
        expect(summary.length()==3 && summary.getString("revision")==hash && summary.getString("baseStyle")=="concise"
            && summary.getString("style")=="detailed")
        val root = Files.createTempDirectory("live-agy-submission").toFile()
        try {
            val dir = root.resolve("runtime/tasks/42").apply { mkdirs() }
            dir.resolve("state.json").writeText(JSONObject().put("id","42").put("state","queued").toString())
            val record = dir.resolve("request.json")
            record.writeText(options.put("id","42").toString())
            expect(TaskDetails.read(root,"42").getJSONObject("liveAgyContext").getString("style")=="detailed")
            record.writeText(options.put(styleKey,"concise").toString())
            expect(!TaskDetails.read(root,"42").has("liveAgyContext"))
            summary.put("prompt", "do not expose")
            record.writeText(options.put(styleKey,"detailed").toString())
            expect(!TaskDetails.read(root,"42").has("liveAgyContext"))
        } finally {root.deleteRecursively()}
        println("PASS LiveAgyContextTest $checks")
    }
}
