// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class GatewayPipeTest {
  @Test fun cancellationAndReaderReleaseExactlyOnce() {
    val streams = AtomicInteger()
    val clients = AtomicInteger()
    val input = object : ByteArrayInputStream(byteArrayOf(12, 16)) {
      override fun close() { streams.incrementAndGet(); super.close() }
    }
    val pipe = GatewayPipe(input,AutoCloseable { clients.incrementAndGet() })
    assertEquals(12,pipe.read())
    assertEquals(0,clients.get())
    val release = CountDownLatch(1)
    val tasks = List(10) { thread { release.await(); pipe.close() } }
    release.countDown()
    tasks.forEach { it.join(2000); assertFalse(it.isAlive) }
    assertEquals(1,streams.get())
    assertEquals(1,clients.get())
  }

  @Test fun closingABrokenStreamStillReleasesProvider() {
    val clients = AtomicInteger()
    val input = object : ByteArrayInputStream(byteArrayOf()) {
      override fun close() { throw IOException("broken pipe") }
    }
    val pipe = GatewayPipe(input,AutoCloseable { clients.incrementAndGet() })
    assertThrows(IOException::class.java) { pipe.close() }
    pipe.close()
    assertEquals(1,clients.get())
  }
}
