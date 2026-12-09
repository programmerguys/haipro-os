package org.agentos.agent.bridge.hotbundle

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Applies an HPD1 patch (`flavors/haipro/ota/hpdiff.py`): bsdiff's copy-with-add / extra / seek model
 * with zlib streams, so nothing beyond `java.util.zip` is needed on the phone.
 *
 * Every number in the patch is untrusted even though the patch file's SHA-256 is signed: the header must
 * name exactly the base we hold (size + SHA-256), every control triple is bounds-checked against the
 * base, the declared result size and the decompressed streams, inflated sizes are capped (no zip bomb),
 * and the rebuilt file must hash to both the header's and the signed manifest's digest before it is
 * accepted. The base is read through a read-only mapping of the on-disk file; the output is a regular
 * file written and fsynced in place (never memfd), ready for fs-verity sealing.
 */
object HotBundleDelta {
  private val MAGIC = byteArrayOf('H'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), '1'.code.toByte())
  const val HEADER_SIZE = 4 + 8 + 8 + 32 + 32 + 4 + 4 + 4
  private const val MAX_CTRL_PER_BYTE = 30L

  /**
   * Inflated control-stream cap: a few varint triples per output byte at most, and never more than the
   * largest bundle we accept, so a hostile header cannot make the inflater buffer ~2 GB (30 × 64 MB).
   */
  internal fun ctrlCap(newSize: Long): Long = minOf(MAX_CTRL_PER_BYTE * (newSize + 1), HotBundleManifest.MAX_BUNDLE_BYTES)

  data class Header(val oldSize: Long, val newSize: Long, val oldSha256: String, val newSha256: String, val ctrl: Int, val diff: Int, val extra: Int)

  fun header(patch: ByteArray): Header {
    if (patch.size < HEADER_SIZE) throw HotBundleRejected("PATCH_CORRUPT", "short header")
    val buf = ByteBuffer.wrap(patch).order(ByteOrder.LITTLE_ENDIAN)
    val magic = ByteArray(4).also { buf.get(it) }
    if (!magic.contentEquals(MAGIC)) throw HotBundleRejected("PATCH_CORRUPT", "magic")
    val oldSize = buf.long
    val newSize = buf.long
    val oldSha = ByteArray(32).also { buf.get(it) }
    val newSha = ByteArray(32).also { buf.get(it) }
    val c = buf.int.toLong() and 0xffffffffL
    val d = buf.int.toLong() and 0xffffffffL
    val e = buf.int.toLong() and 0xffffffffL
    if (oldSize < 0 || newSize <= 0 || newSize > HotBundleManifest.MAX_BUNDLE_BYTES) throw HotBundleRejected("PATCH_CORRUPT", "sizes")
    if (HEADER_SIZE + c + d + e != patch.size.toLong()) throw HotBundleRejected("PATCH_CORRUPT", "stream lengths")
    return Header(oldSize, newSize, hex(oldSha), hex(newSha), c.toInt(), d.toInt(), e.toInt())
  }

  /**
   * Rebuilds [out] from [base] and [patch]. [expectedSha256]/[expectedSize] come from the signed
   * manifest; [out] is deleted on any failure.
   */
  fun apply(base: File, patch: ByteArray, out: File, expectedSha256: String, expectedSize: Long) {
    try {
      applyUnchecked(base, patch, out, expectedSha256, expectedSize)
    } catch (e: HotBundleRejected) {
      out.delete()
      throw e
    } catch (e: Exception) {
      out.delete()
      throw HotBundleRejected("PATCH_CORRUPT", e.message ?: e.javaClass.simpleName)
    }
  }

  private fun applyUnchecked(base: File, patch: ByteArray, out: File, expectedSha256: String, expectedSize: Long) {
    val h = header(patch)
    if (h.newSha256 != expectedSha256 || h.newSize != expectedSize) throw HotBundleRejected("PATCH_TARGET_MISMATCH", "patch does not build the signed file")
    if (!base.isFile || base.length() != h.oldSize) throw HotBundleRejected("BASE_MISMATCH", "base size")
    val baseSha = base.inputStream().use { sha256Hex(it) }
    if (baseSha != h.oldSha256) throw HotBundleRejected("BASE_MISMATCH", "base digest")
    var offset = HEADER_SIZE
    val ctrl = inflate(patch, offset, h.ctrl, ctrlCap(h.newSize), "ctrl"); offset += h.ctrl
    val add = inflate(patch, offset, h.diff, h.newSize, "diff"); offset += h.diff
    val extra = inflate(patch, offset, h.extra, h.newSize, "extra")
    val digest = MessageDigest.getInstance("SHA-256")
    RandomAccessFile(base, "r").use { raf ->
      val old = if (h.oldSize == 0L) ByteBuffer.allocate(0) else raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, h.oldSize)
      FileOutputStream(out).use { fos ->
        val output = BufferedOutputStream(fos, 256 * 1024)
        val chunk = ByteArray(64 * 1024)
        var written = 0L
        var cp = 0; var ap = 0; var ep = 0; var op = 0L
        val cursor = IntArray(1)
        while (cp < ctrl.size) {
          cursor[0] = cp
          val addLen = readVarint(ctrl, cursor)
          val extraLen = readVarint(ctrl, cursor)
          val zz = readVarint(ctrl, cursor)
          cp = cursor[0]
          val seek = (zz ushr 1) xor -(zz and 1)
          if (addLen > h.newSize - written || op + addLen > h.oldSize || ap + addLen > add.size) throw HotBundleRejected("PATCH_CORRUPT", "add out of range")
          var left = addLen.toInt()
          while (left > 0) {
            val n = minOf(left, chunk.size)
            for (i in 0 until n) chunk[i] = (old.get((op + i).toInt()) + add[ap + i]).toByte()
            output.write(chunk, 0, n); digest.update(chunk, 0, n)
            op += n; ap += n; left -= n
          }
          written += addLen
          if (extraLen > h.newSize - written || ep + extraLen > extra.size) throw HotBundleRejected("PATCH_CORRUPT", "extra out of range")
          output.write(extra, ep, extraLen.toInt()); digest.update(extra, ep, extraLen.toInt())
          ep += extraLen.toInt(); written += extraLen
          op += seek
          if (op < 0 || op > h.oldSize) throw HotBundleRejected("PATCH_CORRUPT", "seek out of range")
        }
        if (written != h.newSize || ap != add.size || ep != extra.size) throw HotBundleRejected("PATCH_CORRUPT", "length")
        output.flush()
        fos.fd.sync()
      }
    }
    if (hex(digest.digest()) != expectedSha256) throw HotBundleRejected("SHA_MISMATCH", "rebuilt layer differs from the signed manifest")
  }

  private fun inflate(patch: ByteArray, offset: Int, length: Int, cap: Long, what: String): ByteArray {
    val inflater = Inflater()
    try {
      inflater.setInput(patch, offset, length)
      val out = ByteArrayOutputStream(minOf(cap, 1L shl 20).toInt().coerceAtLeast(64))
      val buffer = ByteArray(64 * 1024)
      while (!inflater.finished()) {
        val n = try { inflater.inflate(buffer) } catch (e: DataFormatException) { throw HotBundleRejected("PATCH_CORRUPT", "$what: ${e.message}") }
        if (n == 0 && !inflater.finished() && (inflater.needsInput() || inflater.needsDictionary())) throw HotBundleRejected("PATCH_CORRUPT", "$what truncated")
        out.write(buffer, 0, n)
        if (out.size() > cap) throw HotBundleRejected("PATCH_CORRUPT", "$what stream too large")
      }
      if (inflater.remaining != 0) throw HotBundleRejected("PATCH_CORRUPT", "$what trailing bytes")
      return out.toByteArray()
    } finally {
      inflater.end()
    }
  }

  private fun readVarint(data: ByteArray, cursor: IntArray): Long {
    var shift = 0
    var result = 0L
    while (true) {
      if (cursor[0] >= data.size) throw HotBundleRejected("PATCH_CORRUPT", "truncated control stream")
      val b = data[cursor[0]++].toInt() and 0xff
      result = result or ((b and 0x7f).toLong() shl shift)
      if (b and 0x80 == 0) return result
      shift += 7
      if (shift > 56) throw HotBundleRejected("PATCH_CORRUPT", "varint too long")
    }
  }
}
