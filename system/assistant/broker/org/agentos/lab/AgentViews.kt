package org.agentos.lab

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.HashMap
import java.util.LinkedHashMap

/** A disposable projection of native thread/turn/item objects, never a conversation database. */
internal class AgentViews {
    companion object {
        private var directoryReady = false
        @JvmField val ROOT = File(TaskBroker.ROOT, "agent-view")
        @JvmField val threads: MutableMap<String, JSONObject> = Collections.synchronizedMap(LinkedHashMap())
        @JvmField val events = SessionEvents()
        private val checkpoints = HashMap<String, Long>()
        private val rawThreads = HashMap<String, JSONObject>()
        private val replies = HashMap<String, MainReplySession>()
        private val liveThreads = HashSet<String>()

        @JvmStatic
        @Throws(Exception::class)
        fun save(thread: JSONObject) {
            synchronized(AgentViews::class.java) {
                val id = thread.getString("id")
                val raw = project(JSONObject(thread.toString()))
                if (id in liveThreads) AgentSessionReducer.retainActiveTurns(raw, rawThreads[id])
                var previous = threads[id]
                if (previous == null) {
                    val saved = File(ROOT, "$id.json")
                    if (saved.isFile) try { previous = MainReplySession.restored(JSONObject(TaskBroker.read(saved))) } catch (_: Exception) { }
                }
                AgentSessionReducer.retainReasoningTiming(raw, previous)
                rawThreads[id] = raw
                val session = replies.getOrPut(id) { MainReplySession(id, null) }
                val view = session.project(raw, previous, true)
                if (!session.hasContract() && previous != null) retainReplies(view, previous)
                threads[id] = view
                events.publish(id, "session/snapshot", JSONObject().put("thread", view))
                checkpoint(view)
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun saveMetadata(metadata: JSONObject) {
            synchronized(AgentViews::class.java) {
                val bounded = AgentViewProjection.mergeMetadata(null, metadata)
                val id = bounded.getString("id")
                val raw = rawThreads[id]
                val view = threads[id]
                if (raw == null || view == null) {
                    save(AgentViewProjection.mergeMetadata(existing(id), metadata))
                    return
                }
                // Metadata has no authority over turns. Keep the raw items used by reply validation
                // and the indexed live items intact when refreshing the conversation summary.
                for (key in AgentViewProjection.METADATA_FIELDS) if (bounded.has(key)) {
                    val value = bounded.get(key)
                    raw.put(key, value)
                    view.put(key, value)
                }
                AgentViewProjection.boundReasoningSummaries(view)
                events.publish(id, "session/snapshot", JSONObject().put("thread", view))
                checkpoint(view)
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun mergeTurnPage(
            id: String,
            page: JSONArray,
            descending: Boolean,
            prepend: Boolean,
            fullItems: Boolean
        ) {
            synchronized(AgentViews::class.java) {
                val previous = existing(id)
                save(AgentViewProjection.mergeTurnPage(previous, page, descending, prepend, fullItems))
            }
        }

        private fun existing(id: String): JSONObject? {
            if (!id.matches(Regex("[a-f0-9-]{36}"))) throw IOException("Invalid conversation identifier")
            rawThreads[id]?.let { return JSONObject(it.toString()) }
            threads[id]?.let { return JSONObject(it.toString()) }
            val file = File(ROOT, "$id.json")
            if (!file.isFile) return null
            val saved = JSONObject(TaskBroker.read(file))
            if (!id.equals(saved.optString("id"))) throw IOException("Existing conversation history identifiers do not match; the original record was preserved")
            return saved
        }

        private fun project(thread: JSONObject): JSONObject {
            val view = JSONObject()
            for (key in arrayOf("id", "name", "preview", "createdAt", "updatedAt", "status", "model", "modelProvider", "source", "turns")) {
                if (thread.has(key)) view.put(key, thread.get(key))
            }
            for (key in arrayOf(
                "historyNotLoaded",
                "historyOmissionCountUnknown",
                "historyOmittedTurns",
                "historyOmittedItems",
                "historyOmittedText",
                "historyOmittedPayloads",
                "_agentViewVersion"
            )) {
                if (thread.has(key)) view.put(key, thread.get(key))
            }
            if (!view.has("turns")) view.put("turns", JSONArray())
            return view
        }

        private fun checkpoint(view: JSONObject) {
            if (!directoryReady) {
                ROOT.mkdirs()
                // init starts the broker as root; the system-UID UI must read its projection.
                android.system.Os.chown(ROOT.path, 1000, 1000)
                android.system.Os.chmod(ROOT.path, 448)
                directoryReady = true
            }
            TaskBroker.write(File(ROOT, view.getString("id") + ".json"), view.toString())
            checkpoints[view.getString("id")] = System.nanoTime()
            index()
        }

        @JvmStatic
        @Throws(Exception::class)
        fun subscribe(request: JSONObject): SessionEvents.Subscription {
            synchronized(AgentViews::class.java) {
                val id = request.getString("threadId")
                val thread = threads[id] ?: throw IOException("THREAD_UNAVAILABLE")
                // Reducer and registration share this monitor: the snapshot covers every seq <= S.
                return events.subscribe(id, thread, request.optString("brokerEpoch"), request.optLong("afterSeq", -1))
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun snapshot(id: String): JSONObject? {
            synchronized(AgentViews::class.java) {
                val thread = threads[id]
                return if (thread == null) null else JSONObject(thread.toString())
            }
        }

        fun workspaceUtterance(thread: String, completed: JSONObject): String? = synchronized(AgentViews::class.java) {
            val turns = rawThreads[thread]?.optJSONArray("turns")
            val turn = turns?.let { MainReplyStream.find(it, completed.getString("id")) }
            latestText(turn?.optJSONArray("items") ?: completed.optJSONArray("items"))
        }

        private fun latestText(items: JSONArray?): String? {
            if (items == null) return null
            for (i in items.length() - 1 downTo 0) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("type") != "userMessage") continue
                val parts = item.optJSONArray("content") ?: return null
                return buildString {
                    for (j in 0 until parts.length()) {
                        val part = parts.optJSONObject(j) ?: continue
                        if (part.optString("type") != "text") continue
                        val text = part.opt("text") as? String ?: continue
                        if (text.isBlank()) continue
                        if (length + text.length + (if (isEmpty()) 0 else 1) > 4_000) return null
                        if (isNotEmpty()) append('\n')
                        append(text)
                    }
                }.takeIf { it.isNotBlank() }
            }
            return null
        }

        /**
         * Archived and permanently deleted threads leave the projection the same way. The last
         * native observation of each thread is kept beside it so a panel source can tell them apart,
         * and a permanent deletion is never overwritten by a later observation.
         */
        @JvmStatic
        fun threadAvailability(thread: String?, state: String) {
            if (thread == null || !thread.matches(Regex("[a-f0-9-]{36}"))) return
            synchronized(AgentViews::class.java) {
                try {
                    val directory = File(ROOT.parentFile, "thread-availability")
                    if (!directory.isDirectory && !directory.mkdirs()) return
                    val file = File(directory, "$thread.json")
                    if (file.isFile) {
                        val value = JSONObject(TaskBroker.read(file))
                        if ("deleted" == value.optString("state") || state == value.optString("state")) return
                    }
                    TaskBroker.write(file, JSONObject().put("schema", "taku.thread-availability/1")
                        .put("threadId", thread).put("state", state)
                        .put("observedAt", System.currentTimeMillis()).toString())
                } catch (_: Exception) {
                    // A missing marker must not fail the native call that observed the thread.
                }
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun replaceTurns(id: String, turns: JSONArray?) {
            synchronized(AgentViews::class.java) {
                val thread = rawThreads[id]?.let { JSONObject(it.toString()) }
                if (thread != null) save(thread.put("turns", turns))
            }
        }

        @JvmStatic
        fun prepareReply(id: String, contract: JSONObject?, enabled: Boolean) {
            synchronized(AgentViews::class.java) {
                if (contract != null) {
                    val session = replies.getOrPut(id) { MainReplySession(id, contract) }
                    session.install(contract)
                    session.prepare(enabled)
                    val raw = rawThreads[id]
                    if (raw != null) {
                        val previous = threads[id]
                        val view = session.project(raw, previous, true)
                        threads[id] = view
                        if (view.toString() != previous?.toString()) {
                            events.publish(id, "session/snapshot", JSONObject().put("thread", view))
                            checkpoint(view)
                        }
                    }
                } else replies[id]?.prepare(enabled)
            }
        }

        @JvmStatic
        fun interruptReply(id: String, turnId: String) {
            synchronized(AgentViews::class.java) {
                val session = replies[id] ?: return
                session.interrupt(turnId, "TURN_INTERRUPTED")
                refreshReplies(id, session)
            }
        }

        private fun refreshReplies(id: String, session: MainReplySession) {
            val view = threads[id] ?: return
            for (change in session.refresh()) events.publish(id, "session/reply", change)
            checkpoint(view)
        }

        private fun retainReplies(view: JSONObject, previous: JSONObject) {
            val turns = view.getJSONArray("turns")
            val old = previous.optJSONArray("turns") ?: return
            for (i in 0 until turns.length()) {
                val turn = turns.getJSONObject(i)
                val retained = MainReplyStream.find(old, turn.getString("id"))?.optJSONObject("mainReplies") ?: continue
                turn.put("mainReplies", retained)
                val items = turn.getJSONArray("items")
                for (id in MainReplyStream.keys(retained)) {
                    val reply = retained.getJSONObject(id)
                    val sourceIds = reply.getJSONObject("provenance").getJSONArray("sourceItemIds")
                    for (j in 0 until sourceIds.length()) MainReplyStream.find(items, sourceIds.getString(j))?.let {
                        it.put("text", if (j == 0) reply.getString("readableText") else "").put("replyId", id)
                        it.remove("content")
                    }
                }
            }
        }


        @JvmStatic
        fun mainReplyRead(input: JSONObject): JSONObject {
            synchronized(AgentViews::class.java) {
                fun error(code: String) = JSONObject().put("ok", false).put("error", JSONObject().put("code", code).put("message", code))
                val id = input.optString("threadId")
                val turnId = input.optString("turnId")
                if (input.optString("action") != "read" || id.isEmpty() || turnId.isEmpty() || input.has("replyId") && input.optString("replyId").isEmpty()) return error("INVALID_ARGUMENT")
                var thread = threads[id]
                if (thread == null && id.matches(Regex("[a-f0-9-]{36}"))) {
                    val file = File(ROOT, "$id.json")
                    if (file.isFile) try { thread = MainReplySession.restored(JSONObject(TaskBroker.read(file))) } catch (_: Exception) { }
                }
                if (thread == null) return error("THREAD_UNAVAILABLE")
                val turn = MainReplyStream.find(thread.optJSONArray("turns") ?: JSONArray(), turnId) ?: return error("TURN_UNAVAILABLE")
                val records = turn.optJSONObject("mainReplies") ?: JSONObject()
                val result = JSONObject().put("ok", true).put("threadId", id).put("turnId", turnId)
                if (input.has("replyId")) {
                    val reply = records.optJSONObject(input.getString("replyId")) ?: return error("REPLY_UNAVAILABLE")
                    return result.put("reply", JSONObject(reply.toString()))
                }
                val summaries = JSONArray()
                for (replyId in MainReplyStream.keys(records).takeLast(32)) {
                    val reply = records.getJSONObject(replyId)
                    summaries.put(JSONObject().put("id", replyId).put("key", reply.getString("key")).put("revision", reply.getInt("revision"))
                        .put("readableText", reply.getString("readableText").take(4000)).put("lifecycle", reply.getJSONObject("lifecycle"))
                        .put("provenance", reply.getJSONObject("provenance")).put("hasCard", reply.optJSONObject("card") != null))
                }
                return result.put("replies", summaries)
            }
        }

        /**
         * Every completed primary reply that carries a card for this task's turn and its last user
         * anchor. Unlike the public read it never truncates, because the caller must see ambiguity.
         */
        @JvmStatic
        fun panelCompletion(threadId: String, turnId: String): JSONObject {
            synchronized(AgentViews::class.java) {
                fun error(code: String) = JSONObject().put("ok", false).put("code", code)
                if (!threadId.matches(Regex("[a-f0-9-]{36}")) || turnId.isEmpty()) return error("INVALID_ARGUMENT")
                var thread = threads[threadId]
                if (thread == null) {
                    val file = File(ROOT, "$threadId.json")
                    if (file.isFile) try { thread = MainReplySession.restored(JSONObject(TaskBroker.read(file))) } catch (_: Exception) { }
                }
                if (thread == null) return error("THREAD_UNAVAILABLE")
                val turn = MainReplyStream.find(thread.optJSONArray("turns") ?: JSONArray(), turnId) ?: return error("TURN_UNAVAILABLE")
                val items = turn.optJSONArray("items") ?: JSONArray()
                var anchor = -1
                for (i in 0 until items.length()) if (items.getJSONObject(i).optString("type") == "userMessage") anchor++
                val records = turn.optJSONObject("mainReplies") ?: JSONObject()
                val found = JSONArray()
                for (replyId in MainReplyStream.keys(records)) {
                    val reply = records.getJSONObject(replyId)
                    if (reply.optJSONObject("lifecycle")?.optString("phase") != "completed") continue
                    if (reply.optJSONObject("card") == null) continue
                    if (reply.optJSONObject("provenance")?.optInt("anchorOrdinal", -1) != anchor) continue
                    found.put(JSONObject(reply.toString()))
                }
                return JSONObject().put("ok", true).put("threadId", threadId).put("turnId", turnId)
                    .put("anchorOrdinal", anchor).put("replies", found)
            }
        }

        @JvmStatic
        fun readableTurn(id: String, turnId: String): String? {
            synchronized(AgentViews::class.java) { return readableTurnOf(threads[id] ?: return null, turnId) }
        }

        /**
         * The readable text of [id]'s latest answered turn, from its view or, when it is not loaded,
         * its saved projection: what the conversation list shows as the Task's reply (ThreadActivity).
         */
        @JvmStatic
        fun latestReadable(id: String): String? {
            synchronized(AgentViews::class.java) {
                var thread = threads[id]
                if (thread?.optJSONArray("turns") == null && id.matches(Regex("[a-f0-9-]{36}"))) {
                    val file = File(ROOT, "$id.json")
                    thread = if (file.isFile) try { MainReplySession.restored(JSONObject(TaskBroker.read(file))) } catch (_: Exception) { null } else null
                }
                val turns = thread?.optJSONArray("turns") ?: return null
                for (i in turns.length() - 1 downTo 0) {
                    val text = readableTurnOf(thread, turns.getJSONObject(i).optString("id"))
                    if (!text.isNullOrBlank()) return text
                }
                return null
            }
        }

        private fun readableTurnOf(thread: JSONObject, turnId: String): String? {
            run {
                val turn = MainReplyStream.find(thread.optJSONArray("turns") ?: return null, turnId) ?: return null
                val items = turn.optJSONArray("items") ?: return ""
                val anchor = (0 until items.length()).count { items.getJSONObject(it).optString("type") == "userMessage" } - 1
                val mainReplies = turn.optJSONObject("mainReplies")
                if (mainReplies != null && mainReplies.length() > 0) {
                    val latest = MainReplyStream.keys(mainReplies).map { mainReplies.getJSONObject(it) }
                        .firstOrNull { it.getJSONObject("provenance").getInt("anchorOrdinal") == anchor }
                    if (latest != null) return latest.getString("readableText")
                }
                val text = ArrayList<String>()
                var lastUser = -1
                for (i in 0 until items.length()) if (items.getJSONObject(i).optString("type") == "userMessage") lastUser = i
                var lastTool = lastUser
                for (i in lastUser + 1 until items.length()) if (items.getJSONObject(i).optString("type") != "agentMessage") lastTool = i
                for (i in lastUser + 1 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (item.optString("type") != "agentMessage") continue
                    val phase = if (item.isNull("phase")) "" else item.optString("phase")
                    if ((phase == "final_answer" || phase.isEmpty() && i > lastTool) && item.optString("text").isNotBlank()) text.add(item.getString("text"))
                }
                return text.joinToString("\n\n")
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun remove(id: String) {
            synchronized(AgentViews::class.java) {
                threads.remove(id)
                checkpoints.remove(id)
                rawThreads.remove(id)
                replies.remove(id)
                liveThreads.remove(id)
                events.publish(id, "session/resync", JSONObject().put("reason", "thread-unavailable"))
                ThreadActivity.forget(id)
                index()
            }
        }

        /** A title written for [id] outside the app server's own rename path (a generated title). */
        @JvmStatic
        fun rename(id: String, name: String) {
            synchronized(AgentViews::class.java) {
                if (!threads.containsKey(id)) return
                try {
                    saveMetadata(JSONObject().put("id", id).put("name", name))
                    index()
                } catch (_: Exception) {
                    // The list still reads the title from ThreadActivity.
                }
            }
        }

        @JvmStatic
        fun runtimeClosed() = runtimeClosed { false }

        /**
         * Codex went away: its conversations' projections are dropped and their open replies end as
         * RUNTIME_LOST. Conversations [keep] names (direct agy ones) do not run on Codex: their
         * projection, live turn and reply state stay exactly as they are.
         */
        @JvmStatic
        fun runtimeClosed(keep: java.util.function.Predicate<String>) {
            synchronized(AgentViews::class.java) {
                for ((id, session) in replies) {
                    if (keep.test(id)) continue
                    val turns = rawThreads[id]?.optJSONArray("turns") ?: continue
                    for (i in 0 until turns.length()) session.interrupt(turns.getJSONObject(i).getString("id"), "RUNTIME_LOST")
                    refreshReplies(id, session)
                }
                try { events.reset() } catch (ignored: Exception) { }
                replies.keys.removeIf { !keep.test(it) }
                rawThreads.keys.removeIf { !keep.test(it) }
                liveThreads.removeIf { !keep.test(it) }
                synchronized(threads) { threads.keys.removeIf { !keep.test(it) } }
                checkpoints.keys.removeIf { !keep.test(it) }
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun index() {
            synchronized(AgentViews::class.java) {
                ROOT.mkdirs()
                val rows = JSONArray()
                for (view in threads.values) {
                    val row = JSONObject()
                    for (key in arrayOf("id", "name", "preview", "createdAt", "updatedAt", "status")) {
                        if (view.has(key)) row.put(key, view.get(key))
                    }
                    // Latest user message, reply and read times, unread, and a generated title. A reply
                    // record dropped as unreadable (saved before the reply protocol was read) is rebuilt here.
                    val id = view.getString("id")
                    if (ThreadActivity.replyPending(id)) ThreadActivity.restoreReply(id, latestReadable(id))
                    ThreadActivity.fields(id, row)
                    rows.put(row)
                }
                TaskBroker.write(File(ROOT, "threads.json"), JSONObject().put("data", ThreadListOrder.sorted(rows)).put("source", "app-server").toString())
            }
        }

        @JvmStatic
        @Throws(Exception::class)
        fun event(event: JSONObject) {
            synchronized(AgentViews::class.java) {
                val method = event.optString("method")
                val params = event.optJSONObject("params") ?: return
                if ("thread/started" == method) {
                    save(params.getJSONObject("thread"))
                    return
                }
                val id = params.optString("threadId")
                threads[id]?.let {
                    // A finished turn's reply as the chat reads it (the reply protocol's readable text), never the raw item.
                    val reply = if (method == "turn/completed") params.optJSONObject("turn")?.optString("id")?.takeIf(String::isNotEmpty)?.let { turn -> readableTurn(id, turn) } else null
                    ThreadActivity.event(method, params, ThreadActivity.hasName(it), System.currentTimeMillis(), reply)
                }
                val raw = rawThreads[id] ?: return
                val view = threads[id] ?: return
                val session = replies[id] ?: return
                val streamed = method == "item/agentMessage/delta" || method == AgentSessionReducer.REASONING_SUMMARY_DELTA
                if (method == "turn/started" || streamed) liveThreads.add(id)
                if (method == "turn/completed") liveThreads.remove(id)
                val update = session.update(raw, view, event) ?: return
                for (change in update.replies) events.publish(id, "session/reply", change)
                val terminalReply = update.replies.any { it.getJSONObject("reply").getJSONObject("lifecycle").getString("phase") != "streaming" }
                val item = update.item
                val turnId = params.optJSONObject("turn")?.optString("id") ?: params.optString("turnId")
                val hidden = item != null && session.hidden(turnId, item.getString("id"))
                if (!hidden) {
                    var publicMethod = method
                    var publicParams = params
                    if (params.has("turn") || params.has("item") || method == "item/agentMessage/delta" && item != null && (update.oldText?.length ?: 0) + params.optString("delta").length != item.optString("text").length) {
                        publicParams = JSONObject()
                        for (key in MainReplyStream.keys(params)) if (key != "turn" && key != "item") publicParams.put(key, params.get(key))
                        if (params.has("turn")) publicParams.put("turn", update.turn)
                        if (params.has("item")) publicParams.put("item", item)
                        else if (method == "item/agentMessage/delta") {
                            publicMethod = "item/started"
                            publicParams.remove("delta")
                            publicParams.put("item", item)
                        }
                    }
                    events.publish(id, publicMethod, publicParams)
                }
                val elapsed = System.nanoTime() - checkpoints.getOrDefault(id, 0L)
                if (!streamed || terminalReply || elapsed >= 250_000_000L) checkpoint(view)
            }
        }
    }
}
