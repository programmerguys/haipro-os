// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.state

import com.haipro.live.state.Envelope
import com.haipro.live.state.StateLog
import java.io.File
import java.nio.file.Files
import org.agentos.agent.bridge.hotbundle.HotCutStateSnapshot
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure-Java StateLog (live kernel) and the Kotlin HotCutStateSnapshot are two implementations of one format,
 * HCS1. They must write the same bytes for the same operations and read each other's files (spec §3.2: the
 * Kotlin class can later delegate to the kernel and `hot_cut/state.kv` never needs migrating).
 */
class StateLogInteropTest {
  private val dir = Files.createTempDirectory("hcs1-interop").toFile()

  @After fun tearDown() { dir.deleteRecursively() }

  /** Mirrors StateKernelTests.interopOps (system/live-kernel/tests/state); the golden came from StateLog. */
  private fun interopOps(put: (String, ByteArray) -> Unit, remove: (String) -> Unit) {
    put("draft/s1", "\u00011\u0001hello".toByteArray())
    put("scroll/v1", """{"mode":"bottom"}""".toByteArray())
    put("session/current", "thr_1".toByteArray())
    remove("scroll/v1")
    put("draft/s1", "\u00012\u0001hello world 你好".toByteArray())
    for (i in 0 until 40) put("k/${i % 5}", "value-$i-${"p".repeat(20)}".toByteArray())
    put("live_state/enveloped", Envelope.encode(1, 7, 1733800000000L, """{"id":"thr_1"}""".toByteArray()))
  }

  @Test fun hotCutStateSnapshotWritesTheStateLogGoldenByteForByte() {
    val golden = File(REPO, "spec/live-state/fixtures/hcs1/interop.kv")
    assertTrue("missing $golden", golden.isFile)
    val file = File(dir, "kotlin/state.kv")
    val kotlin = HotCutStateSnapshot(file, initialCapacity = 1024)
    interopOps(kotlin::put, kotlin::remove)
    kotlin.close()
    assertArrayEquals(golden.readBytes(), file.readBytes())
  }

  @Test fun eachReadsWhatTheOtherWroteInTheSameFile() {
    val file = File(dir, "shared/state.kv")
    val kotlin = HotCutStateSnapshot(file, initialCapacity = 1024)
    kotlin.putString("draft/s1", "typed in Kotlin")
    kotlin.putString("scroll/v", "12.5")
    kotlin.remove("scroll/v")
    kotlin.close()

    val java = StateLog(file, 1024)
    assertEquals("typed in Kotlin", String(java.get("draft/s1")!!))
    assertNull(java.get("scroll/v"))
    java.put("session/current", "thr_9".toByteArray())
    for (i in 0 until 60) java.put("fill/${i % 3}", ByteArray(100) { i.toByte() }) // forces a compaction
    java.close()

    val again = HotCutStateSnapshot(file, initialCapacity = 1024)
    assertEquals(0, again.droppedOnOpen)
    assertEquals("typed in Kotlin", again.getString("draft/s1"))
    assertEquals("thr_9", again.getString("session/current"))
    assertEquals(listOf("fill/0", "fill/1", "fill/2"), again.keys("fill/").sorted())
    assertArrayEquals(ByteArray(100) { 59 }, bytesOf(again, "fill/2"))
    again.close()
  }

  @Test fun anEnvelopedValueIsAPlainValueToHotCutStateSnapshot() {
    val file = File(dir, "env/state.kv")
    val java = StateLog(file, 4096)
    val value = Envelope.encode(Envelope.MAX_VERSION, -1, Envelope.MAX_WRITTEN_AT, ByteArray(Envelope.MAX_PAYLOAD_BYTES) { 7 })
    java.put("big", value)
    java.close()
    val kotlin = HotCutStateSnapshot(file)
    assertEquals(0, kotlin.droppedOnOpen)
    assertEquals(HotCutStateSnapshot.MAX_VALUE_BYTES, value.size)
    assertArrayEquals(value, bytesOf(kotlin, "big"))
    val e = Envelope.decode(bytesOf(kotlin, "big"))!!
    assertEquals(Envelope.MAX_VERSION, e.version)
    assertEquals(0xFFFFFFFFL, e.epoch)
    kotlin.close()
  }

  /** HotCutStateSnapshot only exposes strings; its index holds the exact bytes. */
  @Suppress("UNCHECKED_CAST")
  private fun bytesOf(snapshot: HotCutStateSnapshot, key: String): ByteArray {
    val field = HotCutStateSnapshot::class.java.getDeclaredField("values").apply { isAccessible = true }
    return (field.get(snapshot) as Map<String, ByteArray>).getValue(key)
  }

  companion object {
    /** Gradle runs unit tests in the module directory: system/agent-app/modules/taku-agent/android. */
    val REPO = File("../../../../..").canonicalFile
  }
}
