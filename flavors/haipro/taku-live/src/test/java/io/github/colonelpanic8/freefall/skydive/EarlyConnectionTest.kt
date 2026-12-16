package io.github.colonelpanic8.freefall.skydive

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class EarlyConnectionTest {
    /** Counts connections, which is what this is about. Answers every request of a connection, HEAD after [answer]. */
    private class Host : AutoCloseable {
        private val socket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val url = "http://127.0.0.1:${socket.localPort}/"
        val connections = AtomicInteger()
        val requests = CopyOnWriteArrayList<String>()
        val answer = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val client = socket.accept()
                        connections.incrementAndGet()
                        thread(isDaemon = true) { runCatching { client.use { serve(it) } } }
                    }
                }
            }
        }

        private fun serve(client: java.net.Socket) {
            val input = client.getInputStream()
            while (true) {
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return }.toChar())
                val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                repeat(length) { input.read() }
                requests += head.toString()
                if (head.startsWith("HEAD")) answer.await()
                client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
        }

        override fun close() = socket.close()
    }

    private val host = Host()
    private val client = OkHttpClient()
    private val early = EarlyConnection(client, host.url)

    @After fun close() = host.close()

    private fun offer() =
        client
            .newBuilder()
            .retryOnConnectionFailure(false)
            .build()
            .newCall(Request.Builder().url(host.url).post("{}".toRequestBody("application/json".toMediaType())).build())
            .execute()
            .close()

    @Test
    fun `the offer travels on the connection that was opened early`() =
        runBlocking {
            early.open()
            early.open()
            val waiting = async { early.await() }
            delay(100)
            assertFalse("The handshake is still under way", waiting.isCompleted)
            host.answer.countDown()
            waiting.await()
            offer()
            assertEquals(1, host.connections.get())
            assertEquals(listOf("HEAD", "POST"), host.requests.map { it.substringBefore(' ') })
        }

    @Test
    fun `opening early tells the host nothing about the user`() =
        runBlocking {
            host.answer.countDown()
            early.open()
            early.await()
            val sent = host.requests.single().lowercase()
            for (header in listOf("authorization", "account", "originator", "cookie")) assertFalse(header, sent.contains(header))
        }

    @Test
    fun `without an early connection or with a dead host the offer does not wait`() =
        runBlocking {
            val started = System.nanoTime()
            early.await()
            host.close()
            early.open()
            early.await()
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        }
}
