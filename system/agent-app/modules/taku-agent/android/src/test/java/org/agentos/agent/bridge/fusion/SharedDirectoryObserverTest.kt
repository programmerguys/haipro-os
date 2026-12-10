// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** One real observer per directory, fanned out to every listener (AOSP lets only one FileObserver per inode live). */
class SharedDirectoryObserverTest {
  private lateinit var dir: File
  private var starts = 0
  private var stops = 0
  private var refuse = false
  private val sinks = ArrayList<(Int, String?) -> Unit>()

  @Before fun setUp() {
    SharedDirectoryObserver.resetForTest()
    SharedDirectoryObserver.starter = SharedDirectoryObserver.Starter { _, sink ->
      if (refuse) return@Starter null
      starts++
      sinks += sink
      val stop: () -> Unit = { stops++; sinks -= sink }
      stop
    }
    dir = Files.createTempDirectory("fusion-watch").toFile()
  }

  @After fun tearDown() {
    SharedDirectoryObserver.resetForTest()
    dir.deleteRecursively()
  }

  private fun fire(path: String) = sinks.toList().forEach { it(SharedDirectoryObserver.MASK, path) }

  @Test fun twoListenersShareOneObserverAndBothHearEveryEvent() {
    val heard = ArrayList<String>()
    val a = SharedDirectoryObserver.watch(dir) { _, path -> heard += "a:$path" }
    // Another spelling of the same directory is the same inode, so the same observer.
    val b = SharedDirectoryObserver.watch(File(dir, "../${dir.name}")) { _, path -> heard += "b:$path" }
    assertNotNull(a); assertNotNull(b)
    assertEquals(1, starts)
    fire("feed.json")
    assertEquals(listOf("a:feed.json", "b:feed.json"), heard)
  }

  @Test fun theLastCloseStopsTheObserverAndCloseIsIdempotent() {
    val a = SharedDirectoryObserver.watch(dir) { _, _ -> }!!
    val b = SharedDirectoryObserver.watch(dir) { _, _ -> }!!
    a.close(); a.close()
    assertEquals("b still listens", 0, stops)
    b.close()
    assertEquals(1, stops)
    assertEquals(emptySet<String>(), SharedDirectoryObserver.watched())
    SharedDirectoryObserver.watch(dir) { _, _ -> }
    assertEquals("a later watch starts a fresh observer", 2, starts)
  }

  @Test fun aThrowingListenerDoesNotSilenceTheOthers() {
    var heard = 0
    SharedDirectoryObserver.watch(dir) { _, _ -> throw IllegalStateException("boom") }
    SharedDirectoryObserver.watch(dir) { _, _ -> heard++ }
    fire("feed.json")
    assertEquals(1, heard)
  }

  @Test fun aMissingDirectoryOrARefusedObserverIsNullAndCanBeRetried() {
    assertNull(SharedDirectoryObserver.watch(File(dir, "missing")) { _, _ -> })
    refuse = true
    assertNull(SharedDirectoryObserver.watch(dir) { _, _ -> })
    refuse = false
    assertNotNull(SharedDirectoryObserver.watch(dir) { _, _ -> })
    assertEquals(1, starts)
  }

  @Test fun twoFeedFilesOnOneDirectoryBothWake() {
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":1,"at":1,"boot":"b1"}""")
    val first = FusionInstaller.FeedFile(dir)
    val second = FusionInstaller.FeedFile(dir)
    first.await(0, null, 0); second.await(0, null, 0)
    assertEquals(1, starts)
    val answers = arrayOfNulls<org.json.JSONObject>(2)
    val waiters = listOf(first, second).mapIndexed { i, feed ->
      Thread { answers[i] = feed.waitCall(org.json.JSONObject().put("afterSeq", 1).put("timeoutMs", 10_000)) }.apply { start() }
    }
    Thread.sleep(50)
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":2,"at":1,"boot":"b1"}""")
    fire("feed.json")
    waiters.forEach { it.join(5_000) }
    answers.forEach { assertEquals(false, it!!.getBoolean("timedOut")) }
  }
}
