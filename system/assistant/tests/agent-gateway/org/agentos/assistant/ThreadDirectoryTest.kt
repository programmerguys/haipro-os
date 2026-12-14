// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.function.Supplier
import org.json.JSONArray
import org.json.JSONObject

/** Only the broker's old, exact unsupported-op reply may fall back to a second transport. */
object ThreadDirectoryTest {
    private var assertions = 0
    private fun expect(value: Boolean) {
        check(value)
        assertions++
    }

    private fun read() {
        var legacyReads = 0
        val modern = JSONObject().put("data", JSONArray())
        val original = JSONObject().put("data", JSONArray())
        val legacy = { legacyReads++; original }
        expect(ThreadOrder.directory({ request ->
            expect(request.length() == 1 && request.getString("op") == "threadDirectory")
            modern
        }, legacy) === modern)
        expect(legacyReads == 0)
        val unsupported = "Unsupported native operation"
        expect(ThreadOrder.directory({ throw IOException(unsupported) }, legacy) === original)
        for (failure in listOf(
            IOException("Unsupported native operation "),
            IOException("Invalid native service identity"),
            IOException("Native result exceeds the limit"),
            NativeClient.Failure("PERMISSION_DENIED", unsupported),
            SocketTimeoutException(unsupported),
            IllegalStateException(unsupported),
        )) {
            expect(runCatching { ThreadOrder.directory({ throw failure }, legacy) }.exceptionOrNull() === failure)
        }
        expect(legacyReads == 1)
        val storage = IOException("Conversation service unavailable")
        expect(runCatching {
            ThreadOrder.directory({ throw IOException(unsupported) }, { throw storage })
        }.exceptionOrNull() === storage)
    }

    private fun withdraw() {
        val main = "00000000-0000-4000-8000-000000000001"
        val other = "00000000-0000-4000-8000-000000000002"
        val page = JSONObject().put("data", JSONArray().put(JSONObject().put("id", main)))
        val empty = JSONObject().put("data", JSONArray())
        val large = JSONObject().put("data", JSONArray(List(129) { JSONObject().put("id", main) }))
        var withdrawals = 0
        val invalidate = Runnable { withdrawals++ }
        for ((list, selected) in listOf(page to null, page to other, empty to main, large to main, JSONObject() to main)) {
            expect(ThreadOrder.project(list, selected, { error("unavailable") }, invalidate) === list)
        }
        expect(withdrawals == 5)
        var selected: String? = main
        val identity = JSONObject().put("revision", "a".repeat(64)).put("activation", main)
            .put("output", JSONObject().put("order", JSONArray().put(0)))
        expect(ThreadOrder.project(page, main, {
            selected = other
            identity
        }, invalidate, Supplier { selected }) === page)
        expect(withdrawals == 6)
        // The answer can be missing at the same time the main thread disappears.
        expect(ThreadOrder.project(page, main, {
            selected = null
            null
        }, invalidate, Supplier { selected }) === page)
        expect(withdrawals == 7)
        expect(ThreadOrder.project(page, main, { null }, invalidate) === page)
        expect(ThreadOrder.project(page, main, { throw IOException("BUSY") }, invalidate) === page)
        expect(withdrawals == 7)
        expect(ThreadOrder.project(empty, main, { identity }, Runnable { throw IOException("BUSY") }) === empty)
        expect(ThreadOrder.project(page, main, { identity }, invalidate).has("liveOrder"))
        expect(withdrawals == 7)
    }

    @JvmStatic fun main(args: Array<String>) {
        read()
        withdraw()
        println("ThreadDirectoryTest: $assertions checks passed")
    }
}
