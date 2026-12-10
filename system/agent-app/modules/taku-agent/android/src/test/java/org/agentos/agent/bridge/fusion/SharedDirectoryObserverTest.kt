// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import java.io.File
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * One real observer per directory, fanned out to every listener, and a watch that survives GC, re-registration,
 * a directory created late, removed or replaced, and a kernel that quietly drops it.
 *
 * [FakeInotify] stands in for AOSP's FileObserver with the three behaviours that matter: one descriptor per inode
 * (a second add returns it and takes it over), observers held weakly with a finalizer that removes the descriptor,
 * and a removed directory dropping its watch (DELETE_SELF, then IN_IGNORED).
 */
class SharedDirectoryObserverTest {
  private lateinit var root: File
  private lateinit var dir: File
  private val kernel = FakeInotify()
  private var refuse = false
  /** When set, the starter's Watch does not hold the observer: the shape R8 left in the Pixel 9 release build. */
  private var leakObserver = false

  @Before fun setUp() {
    SharedDirectoryObserver.resetForTest()
    SharedDirectoryObserver.auditPeriodMs = 0
    SharedDirectoryObserver.starter = SharedDirectoryObserver.Starter { directory, sink ->
      if (refuse) return@Starter null
      val observer = FakeInotify.Observer(sink)
      kernel.add(directory, observer)
      if (leakObserver) {
        val wd = kernel.wdOf(directory)
        SharedDirectoryObserver.Watch { kernel.rm(wd) }
      } else {
        SharedDirectoryObserver.Watch { kernel.stop(observer) }
      }
    }
    root = Files.createTempDirectory("fusion-watch").toFile()
    dir = File(root, "fusion").apply { mkdirs() }
  }

  @After fun tearDown() {
    SharedDirectoryObserver.resetForTest()
    root.deleteRecursively()
  }

  private fun recorder(into: MutableList<String>, name: String) =
    SharedDirectoryObserver.Listener { _, path -> into += "$name:${path ?: "rescan"}" }

  @Test fun twoListenersShareOneObserverAndBothHearEveryEvent() {
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    // Another spelling of the same directory is the same inode, so the same observer.
    SharedDirectoryObserver.watch(File(dir, "../${dir.name}"), recorder(heard, "b"))
    assertEquals(1, kernel.adds)
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:feed.json", "b:feed.json"), heard)
  }

  @Test fun theWatchSurvivesGcWhileAnyoneListens() {
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    kernel.collect(rounds = 6)
    assertEquals("the observer is still in the kernel's map", 1, kernel.liveWatches())
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:feed.json"), heard)
  }

  @Test fun theFakeKernelReallyKillsAnUnheldObserver() {
    // Control for the test above: with nothing holding the observer (R8's write-only field removal), one GC is enough.
    leakObserver = true
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    kernel.collectUntil { kernel.liveWatches() == 0 }
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(emptyList<String>(), heard)
  }

  @Test fun aWatchTheKernelDroppedIsReArmedWhenTheDirectoryChangesUnheard() {
    leakObserver = true
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    kernel.collectUntil { kernel.liveWatches() == 0 }
    // The broker renames a feed in: the directory's mtime moves, no event arrives.
    File(dir, "feed.json").writeText("{}")
    dir.setLastModified(dir.lastModified() + 5_000)
    leakObserver = false
    SharedDirectoryObserver.audit()
    assertEquals(1, SharedDirectoryObserver.rearms(dir))
    assertEquals(listOf("a:rescan"), heard)
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:rescan", "a:feed.json"), heard)
  }

  @Test fun aQuietDirectoryIsNotReArmed() {
    SharedDirectoryObserver.watch(dir) { _, _ -> }
    repeat(3) { SharedDirectoryObserver.audit() }
    // An event that changed the directory is not deafness either.
    File(dir, "feed.json").writeText("{}")
    dir.setLastModified(dir.lastModified() + 5_000)
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    SharedDirectoryObserver.audit()
    assertEquals(0, SharedDirectoryObserver.rearms(dir))
    assertEquals(1, kernel.adds)
  }

  @Test fun repeatedRegisterAndCloseKeepsExactlyOneWatchAndCloseIsIdempotent() {
    repeat(20) { round ->
      val heard = CopyOnWriteArrayList<String>()
      val a = SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
      val b = SharedDirectoryObserver.watch(dir, recorder(heard, "b"))
      assertEquals("round $round", 1, kernel.liveWatches())
      a.close(); a.close()
      assertEquals("b still listens (round $round)", 1, kernel.liveWatches())
      kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
      assertEquals(listOf("b:feed.json"), heard)
      b.close(); b.close()
      assertEquals("round $round", 0, kernel.liveWatches())
      assertEquals(emptySet<String>(), SharedDirectoryObserver.watched())
    }
    assertEquals("every round started one fresh observer", 20, kernel.adds)
  }

  @Test fun aLateCloseOfAnOldHandleDoesNotTouchANewerWatch() {
    val old = SharedDirectoryObserver.watch(dir) { _, _ -> }
    old.close()
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "new"))
    old.close()
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("new:feed.json"), heard)
  }

  @Test fun aMissingDirectoryIsCreatedAndWatched() {
    val late = File(root, "late")
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(late, recorder(heard, "a"))
    assertTrue(late.isDirectory)
    kernel.fire(late, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:feed.json"), heard)
  }

  @Test fun aDirectoryThatCannotExistYetIsWatchedOnceItCan() {
    val parent = File(root, "blocked").apply { writeText("a file, not a directory") }
    val target = File(parent, "fusion")
    val heard = CopyOnWriteArrayList<String>()
    val handle = SharedDirectoryObserver.watch(target, recorder(heard, "a"))
    assertNotNull("the handle comes back anyway; the audit retries", handle)
    assertEquals(0, kernel.adds)
    SharedDirectoryObserver.audit()
    assertEquals("still impossible: a rescan tick, no watch", listOf("a:rescan"), heard)
    parent.delete()
    SharedDirectoryObserver.audit()
    assertTrue(target.isDirectory)
    assertEquals(1, kernel.liveWatches())
    kernel.fire(target, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:rescan", "a:rescan", "a:feed.json"), heard)
  }

  @Test fun aRefusedObserverIsRetriedByTheAudit() {
    refuse = true
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    assertEquals(emptySet<String>(), SharedDirectoryObserver.watched())
    refuse = false
    SharedDirectoryObserver.audit()
    assertEquals(setOf(dir.canonicalPath), SharedDirectoryObserver.watched())
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:rescan", "a:feed.json"), heard)
  }

  @Test fun aRemovedDirectoryIsRecreatedAndReArmed() {
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    val before = inode(dir)
    kernel.removeDirectory(dir)
    assertEquals("DELETE_SELF / IN_IGNORED never reach listeners", emptyList<String>(), heard)
    SharedDirectoryObserver.audit()
    assertTrue(dir.isDirectory)
    assertTrue("a new inode", inode(dir) != before)
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:rescan", "a:feed.json"), heard)
  }

  @Test fun aDirectoryReplacedByRenameIsReArmedOnTheNewOne() {
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    // Someone renames a fresh directory over the path; the old inode's watch stays on the moved-away directory.
    val staged = File(root, ".fusion.new").apply { mkdirs() }
    val aside = File(root, "fusion.old")
    assertTrue(dir.renameTo(aside)); assertTrue(staged.renameTo(dir))
    SharedDirectoryObserver.audit()
    assertEquals(1, SharedDirectoryObserver.rearms(dir))
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:rescan", "a:feed.json"), heard)
  }

  @Test fun aReArmOnTheSameInodeStopsTheOldObserverFirst() {
    // MOVE_SELF without a real move: the re-arm lands on the same inode, so the same descriptor. Starting the new
    // observer before stopping the old one would let the old stop remove the new watch.
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    kernel.fire(dir, android.os.FileObserver.MOVE_SELF, null)
    SharedDirectoryObserver.audit()
    assertEquals(1, SharedDirectoryObserver.rearms(dir))
    assertEquals(1, kernel.liveWatches())
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(listOf("a:rescan", "a:feed.json"), heard)
  }

  @Test fun everyAuditTicksEveryListener() {
    val heard = CopyOnWriteArrayList<String>()
    SharedDirectoryObserver.watch(dir, recorder(heard, "a"))
    SharedDirectoryObserver.watch(File(root, "other"), recorder(heard, "b"))
    SharedDirectoryObserver.audit()
    assertEquals(setOf("a:rescan", "b:rescan"), heard.toSet())
  }

  @Test fun thePeriodicAuditorRunsAndStopsWithTheLastListener() {
    SharedDirectoryObserver.auditPeriodMs = 20
    val ticks = CopyOnWriteArrayList<String>()
    val handle = SharedDirectoryObserver.watch(dir, recorder(ticks, "a"))
    eventually("the auditor ticked twice") { ticks.size >= 2 }
    handle.close()
    Thread.sleep(60)
    val after = ticks.size
    Thread.sleep(100)
    assertEquals("no ticks once nobody listens", after, ticks.size)
  }

  @Test fun aThrowingListenerDoesNotSilenceTheOthers() {
    var heard = 0
    SharedDirectoryObserver.watch(dir) { _, _ -> throw IllegalStateException("boom") }
    SharedDirectoryObserver.watch(dir) { _, _ -> heard++ }
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    assertEquals(1, heard)
  }

  @Test fun twoFeedFilesOnOneDirectoryBothWake() {
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":1,"at":1,"boot":"b1"}""")
    val first = FusionInstaller.FeedFile(dir)
    val second = FusionInstaller.FeedFile(dir)
    first.await(0, null, 0); second.await(0, null, 0)
    assertEquals(1, kernel.adds)
    val answers = arrayOfNulls<org.json.JSONObject>(2)
    val waiters = listOf(first, second).mapIndexed { i, feed ->
      Thread { answers[i] = feed.waitCall(org.json.JSONObject().put("afterSeq", 1).put("timeoutMs", 10_000)) }.apply { start() }
    }
    Thread.sleep(50)
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":2,"at":1,"boot":"b1"}""")
    kernel.fire(dir, android.os.FileObserver.MOVED_TO, "feed.json")
    waiters.forEach { it.join(5_000) }
    answers.forEach { assertEquals(false, it!!.getBoolean("timedOut")) }
  }

  @Test fun aFeedWaitAlsoWakesOnARescanTick() {
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":1,"at":1,"boot":"b1"}""")
    val feed = FusionInstaller.FeedFile(dir)
    feed.await(0, null, 0)
    var answer: org.json.JSONObject? = null
    val waiter = Thread { answer = feed.waitCall(org.json.JSONObject().put("afterSeq", 1).put("timeoutMs", 10_000)) }.apply { start() }
    Thread.sleep(50)
    // The event is lost; only the audit notices.
    File(dir, "feed.json").writeText("""{"schema":"haipro.fusion-feed/1","seq":2,"at":1,"boot":"b1"}""")
    SharedDirectoryObserver.audit()
    waiter.join(5_000)
    assertFalse(answer!!.getBoolean("timedOut"))
  }

  private fun eventually(what: String, check: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (!check()) {
      if (System.nanoTime() > deadline) throw AssertionError(what)
      Thread.sleep(5)
    }
  }

  private fun inode(file: File): Any? =
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
}

/** AOSP FileObserver's inotify bookkeeping in miniature (see SharedDirectoryObserverTest). */
private class FakeInotify {
  /** [wd] is its mDescriptors: what stopWatching and finalize remove, whoever else got that descriptor since. */
  class Observer(val sink: (Int, String?) -> Unit) { var wd = -1 }

  private var nextWd = 1
  /** inode → wd: one descriptor per inode, like inotify_add_watch. */
  private val wds = HashMap<Any, Int>()
  /** wd → observer, held weakly like ObserverThread.mRealObservers. */
  private val observers = HashMap<Int, WeakReference<Observer>>()
  private val queue = ReferenceQueue<Observer>()
  private val finalizers = HashMap<java.lang.ref.Reference<*>, Int>()
  var adds = 0
    private set

  @Synchronized fun add(directory: File, observer: Observer) {
    val inode = inodeOf(directory) ?: return
    val wd = wds.getOrPut(inode) { nextWd++ }
    observer.wd = wd
    observers[wd] = WeakReference(observer)
    finalizers[WeakReference(observer, queue)] = wd
    adds++
  }

  @Synchronized fun wdOf(directory: File): Int = wds[inodeOf(directory)] ?: -1

  /** FileObserver.stopWatching(): inotify_rm_watch on its descriptor, whoever else shares it. */
  @Synchronized fun stop(observer: Observer) {
    if (observer.wd < 0) return
    rm(observer.wd)
    observer.wd = -1
    // mDescriptors is null now: its finalizer does nothing.
    finalizers.keys.removeIf { it.get() === observer }
  }

  @Synchronized fun rm(wd: Int) {
    observers.remove(wd)
    wds.entries.removeIf { it.value == wd }
  }

  @Synchronized fun liveWatches(): Int {
    reap()
    return observers.size
  }

  /** The directory removed: the kernel sends DELETE_SELF and IN_IGNORED, then forgets the watch. */
  fun removeDirectory(directory: File) {
    val wd = synchronized(this) { wds[inodeOf(directory)] }
    directory.deleteRecursively()
    if (wd != null) {
      deliver(wd, android.os.FileObserver.DELETE_SELF, null)
      deliver(wd, SharedDirectoryObserver.IGNORED, null)
      rm(wd)
    }
  }

  fun fire(directory: File, event: Int, name: String?) {
    val wd = synchronized(this) { reap(); wds[inodeOf(directory)] } ?: return
    deliver(wd, event, name)
  }

  private fun deliver(wd: Int, event: Int, name: String?) {
    val observer = synchronized(this) { observers[wd]?.get() } ?: return
    observer.sink(event, name)
  }

  /** Runs GC [rounds] times, then the finalizers of collected observers (FileObserver.finalize → stopWatching). */
  fun collect(rounds: Int) {
    repeat(rounds) {
      System.gc()
      @Suppress("UNUSED_VARIABLE") val pressure = ByteArray(4 * 1024 * 1024)
      Thread.sleep(10)
    }
    synchronized(this) { reap() }
  }

  fun collectUntil(done: () -> Boolean) {
    val deadline = System.nanoTime() + 10_000_000_000L
    while (!done()) {
      if (System.nanoTime() > deadline) throw AssertionError("the observer was never collected")
      collect(1)
    }
  }

  private fun reap() {
    while (true) {
      val ref = queue.poll() ?: return
      // FileObserver.finalize → stopWatching: removes its descriptor, even if another observer shares it now.
      val wd = finalizers.remove(ref) ?: continue
      rm(wd)
    }
  }

  private fun inodeOf(directory: File): Any? = try {
    Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
  } catch (_: Exception) {
    null
  }
}
