package org.agentos.agent.bridge.hotbundle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** HPD1 apply: the Python differ's real output, and every way an untrusted patch can lie. */
class HotBundleDeltaTest {
  @get:Rule val tmp = TemporaryFolder()

  private val old = bundleBytes("base", 5000)
  private val new = old.copyOfRange(0, 2000) + "inserted line".toByteArray() + old.copyOfRange(2000, 5000).also { it[100] = 7 }

  private fun base(bytes: ByteArray = old) = tmp.newFile().apply { writeBytes(bytes) }

  private fun rejected(code: String, out: File, block: () -> Unit) {
    try {
      block()
      fail("expected $code")
    } catch (e: HotBundleRejected) {
      assertEquals(e.message, code, e.code)
    }
    assertFalse("a refused patch leaves no output", out.exists())
  }

  @Test fun pythonDifferOutputRebuildsTheSignedLayer() {
    val dir = resourceDir("python-split")
    val patch = File(dir, "delta/app.hbc.hpd1").readBytes()
    val out = File(tmp.root, "app.hbc")
    val expected = File(dir, "app2.sha256").readText().trim()
    val header = HotBundleDelta.header(patch)
    HotBundleDelta.apply(File(dir, "base/app.hbc"), patch, out, expected, header.newSize)
    assertEquals(expected, sha256Hex(out.readBytes()))
  }

  @Test fun copyAddExtraAndSeekRoundTrip() {
    // add 2000 (unchanged prefix), extra 13 (the inserted line), seek 0, then add the shifted rest.
    val patch = TestHpd.encode(old, new, listOf(TestHpd.Triple3(2000, 13, 0), TestHpd.Triple3(3000, 0, 0)))
    val out = File(tmp.root, "out")
    HotBundleDelta.apply(base(), patch, out, sha256Hex(new), new.size.toLong())
    assertArrayEquals(new, out.readBytes())
    // A negative seek re-reads the base: new = old[0:100] + old[0:100].
    val doubled = old.copyOfRange(0, 100) + old.copyOfRange(0, 100)
    HotBundleDelta.apply(base(), TestHpd.encode(old, doubled, listOf(TestHpd.Triple3(100, 0, -100), TestHpd.Triple3(100, 0, 0))), out, sha256Hex(doubled), 200)
    assertArrayEquals(doubled, out.readBytes())
  }

  @Test fun corruptedPatchBytesAreRefused() {
    val patch = TestHpd.simple(old, new)
    val out = File(tmp.root, "out")
    for (index in listOf(HotBundleDelta.HEADER_SIZE + 2, patch.size - 3)) {
      val bad = patch.copyOf().also { it[index] = (it[index].toInt() xor 0x5a).toByte() }
      try {
        HotBundleDelta.apply(base(), bad, out, sha256Hex(new), new.size.toLong())
        fail("corrupted byte $index accepted")
      } catch (e: HotBundleRejected) {
        assert(e.code in setOf("PATCH_CORRUPT", "SHA_MISMATCH")) { e.code }
      }
      assertFalse(out.exists())
    }
    rejected("PATCH_CORRUPT", out) { HotBundleDelta.apply(base(), patch.copyOf(patch.size - 1), out, sha256Hex(new), new.size.toLong()) }
    rejected("PATCH_CORRUPT", out) { HotBundleDelta.apply(base(), "HPD2".toByteArray() + patch.copyOfRange(4, patch.size), out, sha256Hex(new), new.size.toLong()) }
  }

  @Test fun wrongBaseAndWrongTargetAreRefused() {
    val patch = TestHpd.simple(old, new)
    val out = File(tmp.root, "out")
    rejected("BASE_MISMATCH", out) { HotBundleDelta.apply(base(old.copyOf().also { it[10] = 1 }), patch, out, sha256Hex(new), new.size.toLong()) }
    rejected("BASE_MISMATCH", out) { HotBundleDelta.apply(base(old + 1), patch, out, sha256Hex(new), new.size.toLong()) }
    rejected("PATCH_TARGET_MISMATCH", out) { HotBundleDelta.apply(base(), patch, out, sha256Hex(old), new.size.toLong()) }
  }

  @Test fun resultMustHashToTheSignedDigestEvenWhenTheHeaderAgrees() {
    // Header claims sha(new) but the add stream produces different bytes: caught on the rebuilt digest.
    val wrongDiff = ByteArray(minOf(old.size, new.size)) { 1 }
    val patch = TestHpd.encode(old, new, listOf(TestHpd.Triple3(minOf(old.size, new.size).toLong(), (new.size - minOf(old.size, new.size)).toLong(), 0)), diffOverride = wrongDiff)
    rejected("SHA_MISMATCH", File(tmp.root, "out")) { HotBundleDelta.apply(base(), patch, File(tmp.root, "out"), sha256Hex(new), new.size.toLong()) }
  }

  @Test fun outOfRangeControlValuesAreRefused() {
    val out = File(tmp.root, "out")
    // Reads past the end of the base.
    rejected("PATCH_CORRUPT", out) {
      HotBundleDelta.apply(base(), TestHpd.encode(old, new, listOf(TestHpd.Triple3(10, 0, old.size.toLong()), TestHpd.Triple3(10, 0, 0)), diffOverride = ByteArray(20)), out, sha256Hex(new), new.size.toLong())
    }
    // Seeks before the start of the base.
    rejected("PATCH_CORRUPT", out) {
      HotBundleDelta.apply(base(), TestHpd.encode(old, new, listOf(TestHpd.Triple3(10, 0, -11))), out, sha256Hex(new), new.size.toLong())
    }
    // Declares more output than the signed size (decompression-bomb guard on the diff stream).
    rejected("PATCH_CORRUPT", out) {
      HotBundleDelta.apply(base(), TestHpd.encode(old, new, listOf(TestHpd.Triple3(10, 0, 0)), diffOverride = ByteArray(new.size * 4)), out, sha256Hex(new), new.size.toLong())
    }
  }
}
