// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.agentos.agent.bridge.fusion.FusionInstaller
import org.agentos.agent.bridge.fusion.SharedDirectoryObserver
import org.agentos.agent.home.fusion.field.DraftController
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The two feed bugs the Pixel 9 release round found, both invisible to the earlier tests:
 *
 * - Two FileObservers on `files/fusion/` (the JS wait and Home's reader): the second took the first one's inotify
 *   descriptor and Home's notch froze at its first read. Both now go through [SharedDirectoryObserver]; here a fake
 *   starter stands in for inotify, and one event must reach both.
 * - [FusionHost.feed] was "the reader's flow, else an idle one", and parts subscribe while installing, before
 *   [FusionHost.startFeed]: FieldPart latched the idle flow for good and its draft card never popped.
 */
class FusionFeedSubscriptionTest {
  private lateinit var dir: File
  private val starts = ArrayList<File>()
  private val sinks = CopyOnWriteArrayList<(Int, String?) -> Unit>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

  @Before fun setUp() {
    FusionHost.resetForTest()
    SharedDirectoryObserver.resetForTest()
    SharedDirectoryObserver.auditPeriodMs = 0
    SharedDirectoryObserver.starter = SharedDirectoryObserver.Starter { directory, sink ->
      starts += directory
      sinks += sink
      SharedDirectoryObserver.Watch { sinks -= sink }
    }
    dir = Files.createTempDirectory("fusion-feed").toFile()
  }

  @After fun tearDown() {
    scope.cancel()
    FusionHost.resetForTest()
    SharedDirectoryObserver.resetForTest()
    dir.deleteRecursively()
  }

  private fun write(seq: Long, extra: String = "") =
    File(dir, FusionFeedReader.FILE).writeText("""{"schema":"haipro.fusion-feed/1","seq":$seq,"at":1,"boot":"b1"$extra}""")

  /** The broker's way: a new file renamed over feed.json (a new inode, whatever the size and mtime). */
  private fun renameIn(seq: Long) {
    val tmp = File(dir, ".feed.json.tmp")
    tmp.writeText("""{"schema":"haipro.fusion-feed/1","seq":$seq,"at":1,"boot":"b1"}""")
    Files.move(tmp.toPath(), File(dir, FusionFeedReader.FILE).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
  }

  /** What the observer thread would do after the broker renamed a new feed.json into place. */
  private fun brokerReplacedTheFile() = sinks.forEach { it(android.os.FileObserver.MOVED_TO, FusionFeedReader.FILE) }

  private fun eventually(what: String, check: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (!check()) {
      if (System.nanoTime() > deadline) throw AssertionError(what)
      Thread.sleep(10)
    }
  }

  @Test fun theFeedIsOneFlowForTheProcessLife() {
    val before = FusionHost.feed
    write(3)
    FusionHost.startFeed(dir)
    assertSame("a part that subscribed before startFeed holds the very flow the reader writes", before, FusionHost.feed)
    assertEquals(3L, before.value.seq)
  }

  @Test fun aSubscriberFromBeforeTheReaderSeesEveryLaterSnapshot() {
    val seen = CopyOnWriteArrayList<Long>()
    scope.launch { FusionHost.feed.collect { seen += it.seq } }
    write(1)
    FusionHost.startFeed(dir)
    write(2)
    brokerReplacedTheFile()
    eventually("the early subscriber saw seq 2, saw $seen") { seen.contains(2L) }
    assertEquals(-1L, seen.first())
  }

  @Test fun fieldPartsPipelineCollectedDuringInstallGetsTheDraft() {
    // FieldPart's DraftRuntime.start, verbatim, launched before the reader exists (as install does on Main.immediate).
    val sections = CopyOnWriteArrayList<DraftController.Section>()
    scope.launch { FusionHost.feed.map { DraftController.parse(it.raw["field"]) }.distinctUntilChanged().collect { sections += it } }
    assertEquals(listOf(DraftController.Section.EMPTY), sections.toList())
    FusionHost.startFeed(dir)
    write(7, ""","field":{"current":{"draftId":"fd-1","state":"proposed","text":"好的，明天见","target":{"pkg":"com.ss.android.lark"}}}""")
    brokerReplacedTheFile()
    eventually("the draft reached FieldPart's pipeline, saw $sections") { sections.lastOrNull()?.current?.id == "fd-1" }
  }

  @Test fun oneObserverServesTheJsWaitAndHomesReader() {
    write(1)
    val js = FusionInstaller.FeedFile(dir)
    val reader = FusionFeedReader(dir).also { it.start() }
    // The JS side's first wait registers it on the same directory: still one real observer.
    assertTrue(js.waitCall(JSONObject().put("afterSeq", 0).put("timeoutMs", 1000)).has("snapshot"))
    assertEquals("one observer for files/fusion/, however many watch it", 1, starts.size)

    var answer: JSONObject? = null
    val waiter = Thread { answer = js.waitCall(JSONObject().put("afterSeq", 1).put("timeoutMs", 10_000)) }.apply { start() }
    Thread.sleep(50)
    write(2)
    brokerReplacedTheFile()
    waiter.join(5_000)
    assertFalse("the JS wait woke on the event", answer!!.getBoolean("timedOut"))
    eventually("Home's reader also took seq 2") { reader.snapshots.value.seq == 2L }
    reader.stop()
  }

  @Test fun stoppingTheReaderLeavesTheJsWaitWatching() {
    val js = FusionInstaller.FeedFile(dir)
    val reader = FusionFeedReader(dir).also { it.start() }
    js.waitCall(JSONObject().put("afterSeq", 0).put("timeoutMs", 0))
    reader.stop()
    assertEquals(1, sinks.size)
    assertEquals(setOf(dir.canonicalPath), SharedDirectoryObserver.watched())
  }

  @Test fun everyNewerSeqReachesTheFlowOnItsOwnEvent() {
    write(1)
    FusionHost.startFeed(dir)
    val seen = CopyOnWriteArrayList<Long>()
    scope.launch { FusionHost.feed.collect { seen += it.seq } }
    for (seq in 2L..30L) {
      write(seq)
      brokerReplacedTheFile()
      assertEquals("seq $seq landed on its own event", seq, FusionHost.feed.value.seq)
    }
    assertEquals((1L..30L).toList(), seen.toList())
  }

  @Test fun aLostEventIsCaughtByTheNextAudit() {
    write(1)
    FusionHost.startFeed(dir)
    renameIn(2)
    // No event (a dropped watch, a full inotify queue): only the audit's rescan tick notices the new file.
    assertEquals(1L, FusionHost.feed.value.seq)
    SharedDirectoryObserver.audit()
    assertEquals(2L, FusionHost.feed.value.seq)
  }

  @Test fun aRescanTickReReadsOnlyAChangedFile() {
    write(1)
    val reader = FusionFeedReader(dir).also { it.start() }
    assertFalse("nothing moved since the start read", reader.readIfChanged())
    write(2)
    // A different size or mtime (the broker renames, so on a device the inode moves too).
    File(dir, FusionFeedReader.FILE).setLastModified(System.currentTimeMillis() + 5_000)
    assertTrue(reader.readIfChanged())
    assertEquals(2L, reader.snapshots.value.seq)
    assertFalse(reader.readIfChanged())
    reader.stop()
  }

  @Test fun theReaderStartsBeforeTheDirectoryExistsAndFollowsItOnceMade() {
    val late = File(dir, "late/fusion")
    val reader = FusionFeedReader(late).also { it.start() }
    assertTrue("the shared observer made the directory", late.isDirectory)
    File(late, FusionFeedReader.FILE).writeText("""{"schema":"haipro.fusion-feed/1","seq":5,"at":1,"boot":"b1"}""")
    sinks.forEach { it(android.os.FileObserver.MOVED_TO, FusionFeedReader.FILE) }
    assertEquals(5L, reader.snapshots.value.seq)
    reader.stop()
  }
}
