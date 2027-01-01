package io.github.colonelpanic8.freefall.skydive

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStudioRouteTest {
    private fun status(session: String = "a", id: String = "call", phase: String = "pending", connected: Boolean = true) =
        buildJsonObject {
            put("ok", true)
            put("connected", connected)
            put("foreground", true)
            put("sessionId", session)
            put("phase", phase)
            put("lastId", id)
            put("revision", 5)
        }

    private val accepted = buildJsonObject { put("ok", true); put("id", "call") }

    @Test fun `submit once and wait past unrelated and applied states`() = runTest {
        var writes = 0
        val queue = ArrayDeque(listOf(status(), status(id="another",phase="rendered"), status(phase="applied"), status(phase="rendered")))
        val route = LiveStudioRoute({ true }) { method, args ->
            if (method == "status") {
                queue.removeFirst()
            } else {
                writes++
                assertEquals("instruction", method)
                assertEquals(buildJsonObject { put("sessionId","a"); put("text","保持机位") }, Json.parseToJsonElement(args!!))
                accepted
            }
        }
        assertEquals(LiveStudioRoute.Receipt.Rendered, route.run("保持机位"))
        assertEquals(0, queue.size)
        assertEquals(1, writes)
    }

    @Test fun `no submission when offline or disconnected`() = runTest {
        var writes = 0
        val route = LiveStudioRoute({ true }) { method, _ ->
            if (method == "instruction") writes++
            status(connected=false)
        }
        assertEquals(LiveStudioRoute.Receipt.Unavailable, route.run("锁住镜头"))
        assertEquals(0,writes)
    }

    @Test fun `unconfirmed never retries or reports success`() = runTest {
        for (later in listOf(null,status(session="b",phase="rendered"),status(phase="applied"),status(id="other",phase="rendered"))) {
            var writes = 0
            val route = LiveStudioRoute({ true }) { method, _ ->
                when {
                    method == "instruction" -> { writes++; accepted }
                    writes == 0 -> status()
                    else -> later
                }
            }
            assertEquals(LiveStudioRoute.Receipt.Unconfirmed, route.run("左手调光"))
            assertEquals(1,writes)
        }
    }

    @Test fun `failed render is terminal and an inactive session sends nothing`() = runTest {
        val failed = LiveStudioRoute({ true }) { method,_ ->
            if (method == "instruction") accepted else status(phase="failed")
        }
        assertEquals(LiveStudioRoute.Receipt.Failed, failed.run("用右手调光"))
        val muted = LiveStudioRoute({ false }) { _, _ -> throw AssertionError() }
        assertEquals(LiveStudioRoute.Receipt.Unavailable, muted.run("用右手调光"))
    }
}
