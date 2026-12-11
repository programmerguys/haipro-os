package org.agentos.agent.bridge.liveshell.data

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTopicsFileTest {
  @Test fun concurrentWritersNeverTearTheFileAndTheLastWriteCarriesTheNewestContent() {
    val dir = Files.createTempDirectory("live-data").toFile()
    val file = LocalTopicsFile(dir)
    val version = AtomicInteger()
    val inside = AtomicInteger()
    val overlapped = AtomicInteger()
    val start = CountDownLatch(1)
    val threads = (1..8).map {
      Thread {
        start.await()
        repeat(50) {
          file.write {
            if (inside.incrementAndGet() > 1) overlapped.incrementAndGet()
            val v = version.incrementAndGet()
            // Large enough that an unguarded writer would interleave with another on the shared temp file.
            ("{\"v\":$v,\"pad\":\"" + "x".repeat(20_000) + "\"}").also { inside.decrementAndGet() }
          }
        }
      }.also { it.start() }
    }
    start.countDown()
    threads.forEach { it.join() }
    assertEquals("one writer at a time", 0, overlapped.get())
    val text = File(dir, LiveDataBus.LOCAL_FILE).readText()
    assertTrue(text.startsWith("{\"v\":${version.get()},"))
    assertTrue(text.endsWith("\"}"))
    assertFalse("no temp file left behind", File(dir, ".${LiveDataBus.LOCAL_FILE}.tmp").exists())
  }
}
