// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.policy

import com.haipro.live.policy.Builtins
import com.haipro.live.policy.PolicyHost
import com.haipro.live.policy.PolicyParser
import com.haipro.live.policy.PolicySlot
import com.haipro.live.policy.PortSpec
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The Android side of the policy host, on a real directory (no FileObserver: the test feeds file events). */
class AndroidPolicyDirectoryTest {
  private val id = "home.minusone.ime-focus"
  private val port = PortSpec.parse(Builtins.port(id))
  private val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "spec/live-policy").isDirectory }
  private val pre143 = File(repo, "spec/live-policy/fixtures/home.minusone.ime-focus.pre143.json").readBytes()
  private lateinit var base: File
  private lateinit var root: File
  private lateinit var scheduler: ScheduledExecutorService
  private lateinit var dir: AndroidPolicyDirectory
  private val logs = ArrayList<String>()

  @Before fun setUp() {
    base = Files.createTempDirectory("live-policy-test").toFile()
    root = File(base, "live_policy")
    scheduler = Executors.newSingleThreadScheduledExecutor()
    dir = AndroidPolicyDirectory(root, scheduler) { synchronized(logs) { logs += it } }
    dir.prepare()
  }

  @After fun tearDown() {
    scheduler.shutdownNow()
    base.deleteRecursively()
  }

  /** Waits until everything scheduled so far has run. */
  private fun drain() {
    scheduler.submit {}.get(5, TimeUnit.SECONDS)
  }

  /** What the bus does: write a dot-name next to the target, then rename it into place. */
  private fun busPut(bytes: ByteArray, name: String = "$id.json") {
    val tmp = File(root, ".$name.tmp")
    tmp.writeBytes(bytes)
    Files.move(tmp.toPath(), File(root, name).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
  }

  private fun status(): JSONObject = JSONObject(File(root, ".status/$id.json").readText())

  private fun assertRefused(block: () -> Unit) {
    try {
      block()
      fail("expected IOException")
    } catch (e: FileNotFoundException) {
      fail("expected a refusal, got not-found: $e")
    } catch (_: IOException) {
    }
  }

  // ---- Io ------------------------------------------------------------------------------------------------------------

  @Test fun prepareCreatesTheLayout() {
    for (d in AndroidPolicyDirectory.SUBDIRS) assertTrue(d, File(root, d).isDirectory)
  }

  @Test fun readsAreBoundedToMaxPlusOne() {
    File(root, "big.json").writeBytes(ByteArray(200_000) { 'x'.code.toByte() })
    assertEquals(PolicyParser.MAX_BYTES + 1, dir.readBounded("big.json", PolicyParser.MAX_BYTES).size)
    File(root, "small.json").writeBytes(byteArrayOf(1, 2, 3))
    assertArrayEquals(byteArrayOf(1, 2, 3), dir.readBounded("small.json", PolicyParser.MAX_BYTES))
  }

  @Test fun aMissingFileIsNotFound() {
    try {
      dir.readBounded("$id.json", 10)
      fail()
    } catch (_: FileNotFoundException) {
    }
  }

  @Test fun symbolicLinksAreRefusedAtEveryLevel() {
    val outside = File(base, "outside.json").apply { writeText("{}") }
    Files.createSymbolicLink(File(root, "$id.json").toPath(), outside.toPath())
    assertRefused { dir.readBounded("$id.json", 100) }
    // A link to a missing target is still a link, not "absent".
    Files.createSymbolicLink(File(root, "dangling.json").toPath(), File(base, "nope").toPath())
    assertRefused { dir.readBounded("dangling.json", 100) }
    // A sub-directory swapped for a link.
    File(root, ".last_good").deleteRecursively()
    val elsewhere = File(base, "elsewhere").apply { mkdirs() }
    File(elsewhere, "$id.json").writeText("{}")
    Files.createSymbolicLink(File(root, ".last_good").toPath(), elsewhere.toPath())
    assertRefused { dir.readBounded(".last_good/$id.json", 100) }
    assertRefused { dir.writeAtomic(".last_good/$id.json", byteArrayOf(1)) }
    assertEquals("{}", File(elsewhere, "$id.json").readText())
  }

  @Test fun aRootSwappedForALinkIsRefusedAndTheHostFallsBackToBuiltIn() {
    busPut(pre143)
    val real = File(base, "real_policy")
    assertTrue(root.renameTo(real))
    Files.createSymbolicLink(root.toPath(), real.toPath())
    assertRefused { dir.readBounded("$id.json", 100) }
    assertRefused { dir.writeAtomic(".status/$id.json", byteArrayOf(1)) }
    assertRefused { dir.prepare() }
    val slot = PolicyHost("agent", dir).register(port, Builtins.table(id))
    assertEquals(PolicySlot.SOURCE_BUILTIN, slot.source())
    assertEquals(Builtins.digest(id), slot.current().digest)
  }

  @Test fun directoriesAndOddNamesAreRefused() {
    File(root, "adir.json").mkdirs()
    assertRefused { dir.readBounded("adir.json", 100) }
    for (bad in listOf("../x.json", "/etc/passwd", "a/b/c.json", "", ".last_good/../../x", "./x.json", "x y.json")) {
      assertRefused { dir.readBounded(bad, 100) }
      assertRefused { dir.writeAtomic(bad, byteArrayOf(1)) }
    }
  }

  @Test fun writesAreAtomicAndNeverFollowAPlantedTemporaryLink() {
    dir.writeAtomic(".status/$id.json", "one".toByteArray())
    dir.writeAtomic(".status/$id.json", "two".toByteArray())
    assertEquals("two", File(root, ".status/$id.json").readText())
    val victim = File(base, "victim").apply { writeText("keep") }
    Files.createSymbolicLink(File(root, ".status/.$id.json.tmp").toPath(), victim.toPath())
    dir.writeAtomic(".status/$id.json", "three".toByteArray())
    assertEquals("keep", victim.readText())
    assertEquals("three", File(root, ".status/$id.json").readText())
    assertEquals(listOf("$id.json"), File(root, ".status").list()!!.sorted())
    dir.writeAtomic(".quarantine", "q".toByteArray())
    assertEquals("q", File(root, ".quarantine").readText())
  }

  @Test fun deleteRemovesTheLinkNotItsTarget() {
    val victim = File(base, "victim").apply { writeText("keep") }
    Files.createSymbolicLink(File(root, "$id.json").toPath(), victim.toPath())
    dir.delete("$id.json")
    assertFalse(Files.exists(File(root, "$id.json").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    assertEquals("keep", victim.readText())
  }

  @Test fun theTraceRingIsAFileAndALinkedRingIsRefused() {
    val trace = dir.openTrace(".trace/$id.ring", 16)
    trace.record(1, 2, 3, 1, 0, 1, 4, 1, 0)
    assertEquals(1, trace.written())
    assertTrue(File(root, ".trace/$id.ring").length() > 0)
    Files.createSymbolicLink(File(root, ".trace/other.ring").toPath(), File(base, "x.ring").toPath())
    assertRefused { dir.openTrace(".trace/other.ring", 16) }
    assertFalse(File(base, "x.ring").exists())
  }

  @Test fun scheduledTasksRunAndAThrowingOneIsLogged() {
    val ran = java.util.concurrent.CountDownLatch(1)
    dir.schedule(0) { throw IllegalStateException("boom") }
    dir.schedule(5) { ran.countDown() }
    assertTrue(ran.await(5, TimeUnit.SECONDS))
    drain()
    assertTrue(logs.toString(), logs.any { it.contains("boom") })
  }

  // ---- PolicyHost over the directory ---------------------------------------------------------------------------------

  @Test fun aRenamedInTableIsAppliedWithAReceipt() {
    val host = PolicyHost("agent", dir, 4242)
    val slot = host.register(port, Builtins.table(id))
    assertEquals("builtin", status().getJSONObject("active").getString("source"))
    busPut(pre143)
    host.onFileEvent("$id.json")
    assertEquals(PolicySlot.SOURCE_INBOX, slot.source())
    val s = status()
    assertEquals("applied", s.getJSONObject("lastOffer").getString("result"))
    assertEquals(4242, s.getLong("pid"))
    assertTrue(s.getJSONObject("active").getLong("applyMicros") >= 0)
    // The temporary name the bus uses is ignored, and so are the host's own dot files.
    host.onFileEvent(".$id.json.tmp")
    host.onFileEvent(".quarantine")
    assertEquals(PolicySlot.SOURCE_INBOX, slot.source())
  }

  @Test fun anOversizedOrMalformedTableIsRejected() {
    val host = PolicyHost("agent", dir)
    val slot = host.register(port, Builtins.table(id))
    busPut(ByteArray(PolicyParser.MAX_BYTES + 10) { ' '.code.toByte() })
    host.onFileEvent("$id.json")
    assertEquals("POLICY_TOO_LARGE", status().getJSONObject("lastOffer").getString("code"))
    busPut("not json".toByteArray())
    host.onFileEvent("$id.json")
    assertEquals("POLICY_JSON_INVALID", status().getJSONObject("lastOffer").getString("code"))
    assertEquals(PolicySlot.SOURCE_BUILTIN, slot.source())
  }

  @Test fun aLinkedInboxIsRejectedNotFollowed() {
    val host = PolicyHost("agent", dir)
    val slot = host.register(port, Builtins.table(id))
    val outside = File(base, "evil.json").apply { writeBytes(pre143) }
    Files.createSymbolicLink(File(root, "$id.json").toPath(), outside.toPath())
    host.onFileEvent("$id.json")
    assertEquals("rejected", status().getJSONObject("lastOffer").getString("result"))
    assertEquals(PolicySlot.SOURCE_BUILTIN, slot.source())
  }

  @Test fun startUpTakesInboxThenLastGoodThenBuiltIn() {
    // What a commit leaves behind (PolicyHostTest covers the commit itself): .last_good, and an inbox that broke.
    dir.writeAtomic(".last_good/$id.json", pre143)
    File(root, "$id.json").writeText("{ broken")
    val restarted = PolicyHost("agent", dir).register(port, Builtins.table(id))
    assertEquals(PolicySlot.SOURCE_LAST_GOOD, restarted.source())
    File(root, ".last_good/$id.json").writeText("also broken")
    val again = PolicyHost("agent", dir).register(port, Builtins.table(id))
    assertEquals(PolicySlot.SOURCE_BUILTIN, again.source())
    File(root, "$id.json").delete()
    File(root, ".last_good/$id.json").delete()
    assertEquals(PolicySlot.SOURCE_BUILTIN, PolicyHost("agent", dir).register(port, Builtins.table(id)).source())
  }

  @Test fun aFaultRevertsAndPersistsTheQuarantine() {
    val host = PolicyHost("agent", dir)
    val slot = host.register(port, Builtins.table(id))
    busPut(pre143)
    host.onFileEvent("$id.json")
    val bad = slot.current().digest
    host.reportFault(id, "IME_FLAP")
    drain()
    assertEquals(Builtins.digest(id), slot.current().digest)
    assertEquals("reverted", status().getJSONObject("lastOffer").getString("result"))
    assertEquals("IME_FLAP", status().getJSONObject("lastOffer").getString("code"))
    assertTrue(File(root, ".quarantine").readText().contains(bad))
    // A restarted host refuses the quarantined inbox and starts on the built-in table.
    val restarted = PolicyHost("agent", dir).register(port, Builtins.table(id))
    assertEquals(PolicySlot.SOURCE_BUILTIN, restarted.source())
  }

  // ---- LivePolicy without install -------------------------------------------------------------------------------------

  @Test fun withoutInstallEverySlotIsAFreshBuiltInSlot() {
    assertNull(LivePolicy.host())
    val a = LivePolicy.slot(port, Builtins.table(id))
    val b = LivePolicy.slot(port, Builtins.table(id))
    assertNotSame(a, b)
    assertEquals(PolicySlot.SOURCE_BUILTIN, a.source())
    assertEquals(Builtins.digest(id), a.current().digest)
    assertNull(LivePolicy.trace(a))
    LivePolicy.reportFault(a, "IME_FLAP") // a no-op, not a crash
    assertEquals(Builtins.digest(id), a.current().digest)
    try {
      LivePolicy.slot(port, "{}".toByteArray())
      fail()
    } catch (_: IllegalArgumentException) {
    }
    assertNotNull(PolicyInstaller)
  }
}
