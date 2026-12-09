// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Live-OS B3 (spec §4.3, DoD ⑥): the broker's on-phone hot patcher marks a complete delivery with `.atomic` (the
 * SHA-256 of its manifest), and the inbox drain then starts with no debounce. Anything else keeps the 150 ms wait.
 */
class HotInboxAtomicDebounceTest {
  @get:Rule val tmp = TemporaryFolder()
  private val clock = ManualScheduler()
  private val manifestBytes = """{"schema":"haipro.hot-bundle-signed/1","payload":"{}"}""".toByteArray()

  private fun deliverAtomically(manifest: ByteArray = manifestBytes, marker: String = sha256Hex(manifest)) {
    File(tmp.root, "overlay.hbc").writeBytes(ByteArray(16))
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText(marker)
    File(tmp.root, "manifest.json").writeBytes(manifest)
  }

  @Test fun aMatchingMarkerDrainsWithoutDebounce() {
    var settled = 0
    val d = HotInboxDebouncer(tmp.root, clock, { settled += 1 }, debounceMs = 150)
    // The broker's rename order: layer, marker, manifest. The first two events still arm the normal wait…
    File(tmp.root, "overlay.hbc").writeBytes(ByteArray(16))
    d.onEvent("overlay.hbc")
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText(sha256Hex(manifestBytes))
    d.onEvent(HotInboxDebouncer.ATOMIC_MARKER)
    assertFalse("no manifest yet", HotInboxDebouncer.atomicDelivery(tmp.root))
    // …the manifest's MOVED_TO re-arms at 0.
    File(tmp.root, "manifest.json").writeBytes(manifestBytes)
    d.onEvent("manifest.json")
    clock.advance(0)
    assertEquals(1, settled)
    clock.advance(1_000)
    assertEquals("one drain", 1, settled)
  }

  @Test fun aStaleOrForeignMarkerKeepsTheNormalWait() {
    var settled = 0
    val d = HotInboxDebouncer(tmp.root, clock, { settled += 1 }, debounceMs = 150)
    deliverAtomically(marker = sha256Hex("an older manifest".toByteArray()))
    d.onEvent("manifest.json")
    clock.advance(149)
    assertEquals("adb push path", 0, settled)
    clock.advance(1)
    assertEquals(1, settled)
  }

  @Test fun markerShapesThatNeverCount() {
    assertFalse("empty inbox", HotInboxDebouncer.atomicDelivery(tmp.root))
    File(tmp.root, "manifest.json").writeBytes(manifestBytes)
    assertFalse("manifest without marker (adb push)", HotInboxDebouncer.atomicDelivery(tmp.root))
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText("not-a-digest")
    assertFalse("garbage marker", HotInboxDebouncer.atomicDelivery(tmp.root))
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText(sha256Hex(manifestBytes).uppercase())
    assertFalse("digest must be lower-case hex", HotInboxDebouncer.atomicDelivery(tmp.root))
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText(sha256Hex(manifestBytes) + "\n")
    assertTrue("trailing newline tolerated", HotInboxDebouncer.atomicDelivery(tmp.root))
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText("x".repeat(200))
    assertFalse("oversized marker", HotInboxDebouncer.atomicDelivery(tmp.root))
    // Links never count, for the marker or the manifest.
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).delete()
    val elsewhere = File(tmp.newFolder(), "marker").apply { writeText(sha256Hex(manifestBytes)) }
    Files.createSymbolicLink(File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).toPath(), elsewhere.toPath())
    assertFalse("linked marker", HotInboxDebouncer.atomicDelivery(tmp.root))
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).delete()
    File(tmp.root, HotInboxDebouncer.ATOMIC_MARKER).writeText(sha256Hex(manifestBytes))
    File(tmp.root, "manifest.json").delete()
    val target = File(tmp.newFolder(), "m.json").apply { writeBytes(manifestBytes) }
    Files.createSymbolicLink(File(tmp.root, "manifest.json").toPath(), target.toPath())
    assertFalse("linked manifest", HotInboxDebouncer.atomicDelivery(tmp.root))
  }

  @Test fun anOversizedManifestIsNeverHashedOnTheObserverThread() {
    deliverAtomically(manifest = ByteArray(HotBundleManifest.MAX_ENVELOPE_BYTES + 1))
    assertFalse(HotInboxDebouncer.atomicDelivery(tmp.root))
  }

  @Test fun retryKeepsItsOwnDelayEvenWhenAtomic() {
    var settled = 0
    val d = HotInboxDebouncer(tmp.root, clock, { settled += 1 }, debounceMs = 150)
    deliverAtomically()
    d.retry(1_000) // e.g. NOT_READY: a retry is a deliberate wait, not a settle
    clock.advance(999)
    assertEquals(0, settled)
    clock.advance(1)
    assertEquals(1, settled)
  }
}
