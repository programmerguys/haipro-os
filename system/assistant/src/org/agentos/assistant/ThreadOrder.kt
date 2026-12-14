// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import java.io.IOException
import java.util.function.Supplier
import org.json.JSONArray
import org.json.JSONObject

/** Shared by the signed UI gateway and the Agent's threads/list after their own access checks.
 * The broker remains authoritative for visibility, page boundaries, content and read marks.
 * Only positions in this one reply are sent to the isolated program and accepted back. */
internal object ThreadOrder {
    private const val TARGET = "assistant.threadOrder"
    private const val MAX_ROWS = 128
    private val digest = Regex("[0-9a-f]{64}")

    /** Keep selection and presentation on the same canonical broker snapshot path. Only
     * the previous broker's explicit unsupported-op response permits a legacy queue task. */
    fun directory(): JSONObject = directory(
        { request -> NativeClient.exchange(request, 40_000) },
        { TaskRequests.control("thread/list", JSONObject()) },
    )

    fun directory(exchange: (JSONObject) -> JSONObject, legacy: () -> JSONObject): JSONObject =
        try {
            exchange(JSONObject().put("op", "threadDirectory"))
        } catch (failure: IOException) {
            if (failure.javaClass != IOException::class.java || failure.message != "Unsupported native operation") throw failure
            legacy()
        }

    fun list(context: Context): JSONObject {
        val sequence = LiveProgramClient.begin()
        val withdraw = Runnable { LiveProgramClient.withdraw(context, TARGET, sequence) }
        // Collect and clean once. A broker failure must propagate to the caller as it did before.
        val result = try {
            AgentGatewayProtocol.clean(directory(), 0) as JSONObject
        } catch (failure: Exception) {
            invalidate(withdraw)
            throw failure
        }
        // The broker never supplies an adoption receipt. Only an accepted result below can create it.
        result.remove("liveOrder")
        fun selected() = try {
            context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE).getString(MainThread.KEY, null)
        } catch (_: RuntimeException) { null }
        return project(result, selected(), { facts -> LiveProgramClient.invoke(context, TARGET, facts, sequence) },
            withdraw, Supplier { selected() })
    }

    private fun invalidate(withdraw: Runnable) {
        try { withdraw.run() } catch (_: Exception) { /* Preserve the native outcome. */ }
    }

    /** ThreadListOrder.seconds uses zero for unavailable timestamps and accepts both seconds and ms. */
    private fun seconds(value: Any?): Long? {
        val n = when (value) {
            null, JSONObject.NULL -> 0L
            is Int -> value.toLong()
            is Long -> value
            is String -> value.trim().toLongOrNull() ?: return null
            else -> return null
        }
        if (n < 0) return null
        return if (n >= 100_000_000_000L) n / 1000L else n
    }

    private fun facts(rows: JSONArray, main: String): JSONObject? {
        val items = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return null
            val id = row.opt("id") as? String ?: return null
            if (!AgentGatewayProtocol.isUuid(id) || !seen.add(id)) return null
            val state = when (val status = row.opt("status")) {
                null, JSONObject.NULL -> "idle"
                is String -> status
                is JSONObject -> status.opt("type") as? String
                else -> null
            }
            if (state.isNullOrBlank()) return null
            val unread = if (row.isNull("unread")) false else row.opt("unread") as? Boolean ?: return null
            items.put(JSONObject().put("id", i)
                .put("updatedAt", seconds(row.opt("updatedAt")) ?: return null)
                .put("createdAt", seconds(row.opt("createdAt")) ?: return null)
                .put("unread", unread)
                .put("active", state == "active").put("main", id == main))
        }
        // The startup path can promote the first row when the stored main thread disappeared.
        // An explicit empty selection is different: the owner chose to start a new conversation.
        if (main.isNotEmpty() && main !in seen) return null
        return JSONObject().put("items", items)
    }

    @JvmOverloads
    fun project(list: JSONObject, main: String?, invoke: (JSONObject) -> JSONObject?,
                withdraw: Runnable = Runnable {}, selected: Supplier<String?> = Supplier { main }): JSONObject {
        fun unavailable(): JSONObject {
            invalidate(withdraw)
            return list
        }
        val rows = list.optJSONArray("data") ?: return unavailable()
        val size = rows.length()
        if (main == null || size !in 1..MAX_ROWS) return unavailable()
        val facts = facts(rows, main) ?: return unavailable()
        val reply = try { invoke(facts) } catch (_: Exception) { null }
        if (selected.get() != main) return unavailable()
        if (reply == null) return list
        if (reply.length() != 3) return list
        val revision = reply.opt("revision") as? String ?: return list
        val activation = reply.opt("activation") as? String ?: return list
        if (!digest.matches(revision) || !AgentGatewayProtocol.isUuid(activation)) return list
        val output = reply.optJSONObject("output") ?: return list
        val order = output.optJSONArray("order") ?: return list
        if (output.length() != 1 || order.length() != size) return list
        val seen = BooleanArray(size)
        val rearranged = JSONArray()
        for (i in 0 until size) {
            val index = when (val raw = order.opt(i)) {
                is Int -> raw
                is Long -> if (raw in 0L until size.toLong()) raw.toInt() else return list
                else -> return list
            }
            if (index !in seen.indices || seen[index]) return list
            seen[index] = true
            rearranged.put(rows.get(index))
        }
        val result = JSONObject()
        for (key in list.keys()) if (key != "data") result.put(key, list.get(key))
        return result.put("data", rearranged)
            .put("liveOrder", JSONObject().put("revision", revision).put("activation", activation))
    }
}
