package org.agentos.agent.live.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Against a real socket. The answers are written the way `llama-server` writes them. */
class LocalModelTest {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val asked = CopyOnWriteArrayList<String>()
    private val model = LocalModel("http://127.0.0.1:${server.localPort}/v1")

    @After fun close() = server.close()

    /** Answers one request with [status] and [body], then hangs up, or first waits when [stuck]. */
    private fun answer(
        status: Int,
        body: String,
        stuck: Boolean = false,
    ) = thread {
        runCatching {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                val head = generateSequence { reader.readLine().takeIf { !it.isNullOrEmpty() } }.toList()
                val length = head.firstOrNull { it.startsWith("Content-Length", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                val sent = CharArray(length).also { if (length > 0) reader.read(it) }
                asked += head.joinToString("\n") + "\n\n" + String(sent)
                socket.getOutputStream().run {
                    write("HTTP/1.1 $status X\r\nConnection: close\r\n\r\n$body".toByteArray())
                    flush()
                }
                if (stuck) Thread.sleep(5_000)
            }
        }
    }

    private fun piece(text: String) = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}}}]}\n\n"

    private val question = JsonObject(mapOf("model" to JsonPrimitive("m")))
    private var begun = 0

    private fun read() = model.read(model.ask(question)) { begun++ }

    @Test fun theAnswerComesInPieces() {
        answer(200, "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n" + piece("{\"action\":") + piece("\"done\"}") + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1300}}\n\ndata: [DONE]\n\n")
        val answer = read()
        assertEquals("{\"action\":\"done\"}", answer.text)
        assertEquals("1300", answer.usage!!["prompt_tokens"].toString())
        assertEquals(1, begun)
        assertTrue(asked.single().startsWith("POST /v1/chat/completions HTTP/1.1"))
        assertTrue(asked.single().endsWith("{\"model\":\"m\"}"))
        assertTrue("it sees its own address, not the detour", "Host: 127.0.0.1:${server.localPort}" in asked.single())
    }

    @Test fun theModelsAreListed() {
        answer(200, "{\"object\":\"list\",\"data\":[{\"id\":\"qwen3-vl-2b\"},{\"id\":\"other\"}]}")
        assertEquals(listOf("qwen3-vl-2b", "other"), model.models())
        assertTrue(asked.single().startsWith("GET /v1/models HTTP/1.1"))
    }

    @Test fun whatBreaksOffIsTriedAgainAndWhatIsRefusedIsNot() {
        answer(200, piece("{\"action\":"))
        assertThrows(IOException::class.java) { read() }
        answer(503, "{\"error\":{\"message\":\"Loading model\"}}")
        assertThrows(IOException::class.java) { read() }
        answer(400, "{\"error\":{\"message\":\"too long\"}}")
        val refused = assertThrows(LocalModel.Refused::class.java) { read() }
        assertEquals(400, refused.code)
        assertEquals("too long", refused.message)
        answer(200, "data: {\"error\":{\"message\":\"out of memory\"}}\n\n")
        assertEquals("out of memory", assertThrows(LocalModel.Refused::class.java) { read() }.message)
    }

    @Test fun itIsNotFollowedElsewhere() {
        answer(302, "")
        assertThrows(LocalModel.Refused::class.java) { read() }
    }

    @Test fun cancellingEndsTheWait() {
        answer(200, piece("{"), stuck = true)
        val call = model.ask(question)
        val started = System.nanoTime()
        assertThrows(IOException::class.java) { model.read(call) { thread { call.cancel() } } }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 4_000)
    }
}
