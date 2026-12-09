package org.agentos.agent.bridge.hotbundle

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

/**
 * Applies an HPD1 patch (`flavors/haipro/ota/hpdiff.py`): bsdiff's copy-with-add / extra / seek model
 * with zlib streams, so nothing beyond `java.util.zip` is needed on the phone.
 *
 * Every number in the patch is untrusted even though the patch file's SHA-256 is signed: the header must
 * name exactly the base we hold (size + SHA-256), every control triple is bounds-checked against the
 * base, the declared result size and the decompressed streams, and the rebuilt file must hash to both
 * the header's and the signed manifest's digest before it is accepted.
 *
 * Memory is bounded by construction, not by caps alone: the three zlib streams are read incrementally
 * through [InflaterInputStream] (64 KiB windows, never inflated into one array), the base is read with
 * positioned `RandomAccessFile` reads (no long-lived `mmap`, so a truncated or failing file is an
 * `IOException`, never a `SIGBUS`), and the output is a regular file written and fsynced in place (never
 * memfd), ready for fs-verity sealing. Work is bounded too: every control triple after the first must
 * produce at least one output byte, so a stream of zero-progress triples cannot spin the CPU.
 */
object HotBundleDelta {
  private val MAGIC = byteArrayOf('H'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), '1'.code.toByte())
  const val HEADER_SIZE = 4 + 8 + 8 + 32 + 32 + 4 + 4 + 4
  private const val MAX_CTRL_PER_BYTE = 4L
  private const val CTRL_SLACK = 64L
  /** Absolute ceiling on the inflated control stream, whatever the header says. */
  const val MAX_CTRL_BYTES = 16L * 1024 * 1024
  private const val WINDOW = 64 * 1024

  /**
   * Inflated control-stream cap. Every triple after the first produces at least one output byte and a
   * real one (hpdiff matches are >= 16 bytes) costs well under 4 bytes of varints per output byte; the
   * slack covers the single leading zero-progress triple. Never above [MAX_CTRL_BYTES].
   */
  internal fun ctrlCap(newSize: Long): Long = minOf(MAX_CTRL_PER_BYTE * newSize + CTRL_SLACK, MAX_CTRL_BYTES)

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
    if (oldSize < 0 || oldSize > HotBundleManifest.MAX_BUNDLE_BYTES || newSize <= 0 || newSize > HotBundleManifest.MAX_BUNDLE_BYTES) {
      throw HotBundleRejected("PATCH_CORRUPT", "sizes")
    }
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
    val ctrlAt = HEADER_SIZE
    val diffAt = ctrlAt + h.ctrl
    val extraAt = diffAt + h.diff
    val digest = MessageDigest.getInstance("SHA-256")
    // One descriptor for hashing and reading the base: a slot swap mid-apply cannot change what we read.
    RandomAccessFile(base, "r").use { raf ->
      if (raf.length() != h.oldSize) throw HotBundleRejected("BASE_MISMATCH", "base size")
      if (sha256Hex(raf) != h.oldSha256) throw HotBundleRejected("BASE_MISMATCH", "base digest")
      PatchStream(patch, ctrlAt, h.ctrl, ctrlCap(h.newSize), "ctrl").use { ctrl ->
      PatchStream(patch, diffAt, h.diff, h.newSize, "diff").use { add ->
      PatchStream(patch, extraAt, h.extra, h.newSize, "extra").use { extra ->
      FileOutputStream(out).use { fos ->
        val output = BufferedOutputStream(fos, 256 * 1024)
        val oldChunk = ByteArray(WINDOW)
        val chunk = ByteArray(WINDOW)
        var written = 0L
        var op = 0L
        var triples = 0L
        while (true) {
          val addLen = ctrl.readVarint(first = true) ?: break
          val extraLen = ctrl.readVarint(first = false)!!
          val zz = ctrl.readVarint(first = false)!!
          val seek = (zz ushr 1) xor -(zz and 1)
          // Only a leading triple may skip output (it seeks to the first match); any later one is a
          // work-amplification attempt (millions of no-op triples), refused before it costs anything.
          if (addLen == 0L && extraLen == 0L && triples > 0) throw HotBundleRejected("PATCH_CORRUPT", "zero-progress control triple")
          triples += 1
          if (addLen < 0 || addLen > h.newSize - written || op + addLen > h.oldSize) throw HotBundleRejected("PATCH_CORRUPT", "add out of range")
          var left = addLen
          if (left > 0) raf.seek(op)
          while (left > 0) {
            val n = minOf(left, WINDOW.toLong()).toInt()
            raf.readFully(oldChunk, 0, n)
            add.readFully(chunk, n, "add out of range")
            for (i in 0 until n) chunk[i] = (oldChunk[i] + chunk[i]).toByte()
            output.write(chunk, 0, n); digest.update(chunk, 0, n)
            op += n; left -= n
          }
          written += addLen
          if (extraLen < 0 || extraLen > h.newSize - written) throw HotBundleRejected("PATCH_CORRUPT", "extra out of range")
          left = extraLen
          while (left > 0) {
            val n = minOf(left, WINDOW.toLong()).toInt()
            extra.readFully(chunk, n, "extra out of range")
            output.write(chunk, 0, n); digest.update(chunk, 0, n)
            left -= n
          }
          written += extraLen
          op += seek
          if (op < 0 || op > h.oldSize) throw HotBundleRejected("PATCH_CORRUPT", "seek out of range")
        }
        if (written != h.newSize) throw HotBundleRejected("PATCH_CORRUPT", "length")
        add.finish(); extra.finish(); ctrl.finish()
        output.flush()
        fos.fd.sync()
      }
      }
      }
      }
    }
    if (hex(digest.digest()) != expectedSha256) throw HotBundleRejected("SHA_MISMATCH", "rebuilt layer differs from the signed manifest")
  }

  private fun sha256Hex(raf: RandomAccessFile): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(WINDOW)
    raf.seek(0)
    while (true) {
      val n = raf.read(buffer)
      if (n < 0) break
      digest.update(buffer, 0, n)
    }
    return hex(digest.digest())
  }

  /**
   * One zlib stream of the patch, inflated on demand through [InflaterInputStream] with a 64 KiB
   * window. At most [cap] bytes may come out (one more is a rejection, found while reading, not after
   * buffering), a truncated stream is a rejection, and [finish] proves the stream ended exactly: no
   * inflated bytes left over and no compressed bytes after the zlib trailer.
   */
  private class PatchStream(patch: ByteArray, offset: Int, length: Int, private val cap: Long, private val what: String) : AutoCloseable {
    private val source = ByteArrayInputStream(patch, offset, length)
    private val inflater = Inflater()
    private val input = InflaterInputStream(source, inflater, WINDOW)
    private val window = ByteArray(WINDOW)
    private var pos = 0
    private var limit = 0
    private var total = 0L
    private var eof = false

    /** Refills [window]; false at the end of the stream. */
    private fun fill(): Boolean {
      if (eof) return false
      val n = try {
        input.read(window, 0, WINDOW)
      } catch (e: EOFException) {
        throw HotBundleRejected("PATCH_CORRUPT", "$what truncated")
      } catch (e: ZipException) {
        throw HotBundleRejected("PATCH_CORRUPT", "$what: ${e.message}")
      }
      if (n < 0) { eof = true; return false }
      total += n
      if (total > cap) throw HotBundleRejected("PATCH_CORRUPT", "$what stream too large")
      pos = 0; limit = n
      return true
    }

    private fun readByte(): Int {
      if (pos == limit && !fill()) return -1
      return window[pos++].toInt() and 0xff
    }

    fun readFully(into: ByteArray, n: Int, onShort: String) {
      var done = 0
      while (done < n) {
        if (pos == limit && !fill()) throw HotBundleRejected("PATCH_CORRUPT", onShort)
        val k = minOf(n - done, limit - pos)
        System.arraycopy(window, pos, into, done, k)
        pos += k; done += k
      }
    }

    /** A varint, or null at a clean end of stream before its first byte (only when [first]). */
    fun readVarint(first: Boolean): Long? {
      var shift = 0
      var result = 0L
      while (true) {
        val b = readByte()
        if (b < 0) {
          if (first && shift == 0) return null
          throw HotBundleRejected("PATCH_CORRUPT", "truncated control stream")
        }
        result = result or ((b and 0x7f).toLong() shl shift)
        if (b and 0x80 == 0) return result
        shift += 7
        if (shift > 56) throw HotBundleRejected("PATCH_CORRUPT", "varint too long")
      }
    }

    /** The stream must be fully consumed and must end exactly at its zlib trailer. */
    fun finish() {
      if (pos != limit || fill()) throw HotBundleRejected("PATCH_CORRUPT", "length")
      if (!inflater.finished()) throw HotBundleRejected("PATCH_CORRUPT", "$what truncated")
      if (inflater.remaining != 0 || source.available() != 0) throw HotBundleRejected("PATCH_CORRUPT", "$what trailing bytes")
    }

    override fun close() {
      inflater.end()
    }
  }

}
