// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every shape a share-sheet intent takes (contract §3.5 「分享入口」, DoD ShareIntakeTest). */
class ShareIntakeTest {
  private val cache: File = Files.createTempDirectory("fusion-share-test").toFile()

  @After fun clean() { cache.deleteRecursively() }

  /** Streams by URI: bytes, or a failure, or a provider that hangs until released. */
  private class FakeOpener : ShareIntake.Opener {
    val bytes = HashMap<String, ByteArray>()
    val meta = HashMap<String, ShareIntake.Meta>()
    val failOpen = HashSet<String>()
    val failRead = HashSet<String>()
    val hang = HashSet<String>()
    val release = CountDownLatch(1)
    val opened = ArrayList<String>()
    override fun meta(uri: String) = meta[uri] ?: ShareIntake.Meta(null, null, null)
    override fun open(uri: String): InputStream? {
      synchronized(opened) { opened += uri }
      if (uri in failOpen) throw SecurityException("no grant")
      if (uri in hang) return object : InputStream() {
        override fun read(): Int { release.await(30, TimeUnit.SECONDS); throw IOException("closed") }
        override fun read(b: ByteArray, off: Int, len: Int): Int = read()
      }
      if (uri in failRead) return object : InputStream() { override fun read(): Int = throw IOException("provider died") }
      return bytes[uri]?.let { ByteArrayInputStream(it) }
    }
  }

  private fun input(action: String = "android.intent.action.SEND", type: String? = "text/plain", text: String? = null,
                    subject: String? = null, streams: List<ShareIntake.Stream> = emptyList()) =
    ShareIntake.Input(action, type, text, subject, streams)

  @Test fun onlyASubjectIsNothingToKeep() {
    val r = ShareIntake.intake(input(subject = "Quiet software"), cache, FakeOpener(), "浏览器")
    assertTrue(r.empty)
    assertEquals("none", r.target.kind)
    assertNull(r.stage)
  }

  @Test fun aLinkIsTheFirstHttpAddressAndTheCardSaysWhereFrom() {
    val r = ShareIntake.intake(input(text = "Quiet software https://example.com/essays/quiet-software. And more http://b.example", subject = "Quiet software"),
      cache, FakeOpener(), "浏览器")
    val link = r.items.single() as ShareIntake.Item.Link
    assertEquals("https://example.com/essays/quiet-software", link.url)
    assertEquals("Quiet software", link.title)
    assertEquals("link", r.target.kind)
    assertEquals("Quiet software", r.target.title)
    assertEquals("浏览器 · example.com", r.target.subtitle)                // frame c4's second line
    assertEquals(JSONObject().put("type", "share").put("kind", "link").put("title", "Quiet software")
      .put("subtitle", "浏览器 · example.com").put("count", 1).toString(), r.target.toJson().toString())
  }

  @Test fun plainTextWithoutAnAddressIsText() {
    val r = ShareIntake.intake(input(text = "  first line\nsecond  "), cache, FakeOpener(), "便签")
    assertEquals(ShareIntake.Item.Text("first line\nsecond"), r.items.single())
    assertEquals("first line", r.target.title)
    assertEquals(null, ShareIntake.firstUrl("ftp://x.example and mailto:a@b"))
  }

  @Test fun textAndAStreamAreBothKept() {
    val opener = FakeOpener()
    opener.bytes["content://p/1"] = ByteArray(2048) { 1 }
    opener.meta["content://p/1"] = ShareIntake.Meta("paper.pdf", 2048, "application/pdf")
    val r = ShareIntake.intake(input(type = "application/pdf", text = "see https://a.example/x", streams = listOf(ShareIntake.Stream("content://p/1", "application/pdf"))),
      cache, opener, "文件")
    assertEquals(2, r.items.size)
    val file = r.items[1] as ShareIntake.Item.File
    assertEquals("1-paper.pdf", file.name)
    assertEquals("file", file.kind)
    assertEquals(2048L, File(file.path).length())
    assertTrue(File(file.path).parentFile.parentFile == File(cache, "fusion-share"))
    assertEquals("file", r.target.kind)
    assertEquals("paper.pdf", r.target.title)
    assertEquals("文件 · 2 KB", r.target.subtitle)
  }

  @Test fun moreThanTenStreamsKeepTheFirstTenAndCountTheRest() {
    val opener = FakeOpener()
    val streams = (1..12).map { i ->
      opener.bytes["content://media/$i"] = byteArrayOf(i.toByte())
      opener.meta["content://media/$i"] = ShareIntake.Meta("IMG_$i.jpg", 1, "image/jpeg")
      ShareIntake.Stream("content://media/$i", "image/*")
    }
    val r = ShareIntake.intake(input("android.intent.action.SEND_MULTIPLE", "image/*", streams = streams), cache, opener, "相册")
    assertEquals(10, r.items.size)
    assertEquals(2, r.dropped)
    assertEquals((1..10).map { "content://media/$it" }, opener.opened)
    assertTrue(r.items.all { (it as ShareIntake.Item.File).kind == "image" })
    assertEquals("images", r.target.kind)
    assertEquals(10, r.target.count)
    assertEquals(10, r.stage!!.list()!!.size)
  }

  @Test fun emptyAndDuplicateStreamsAreIgnored() {
    val opener = FakeOpener()
    opener.bytes["content://p/a"] = byteArrayOf(1, 2)
    val r = ShareIntake.intake(input(streams = listOf(ShareIntake.Stream("", null), ShareIntake.Stream("content://p/a", null),
      ShareIntake.Stream("content://p/a", null))), cache, opener, "x")
    assertEquals(1, r.items.size)
    assertEquals(0, r.dropped)
    val file = r.items.single() as ShareIntake.Item.File
    assertEquals("application/octet-stream", file.mime)
    assertEquals("1-shared-1", file.name)
  }

  @Test fun aStreamThatCannotBeReadIsSkippedAndCounted() {
    val opener = FakeOpener()
    opener.failOpen += "content://p/denied"
    opener.failRead += "content://p/broken"
    opener.bytes["content://p/ok"] = byteArrayOf(7)
    val r = ShareIntake.intake(input(streams = listOf("content://p/denied", "content://p/broken", "content://p/missing", "content://p/ok")
      .map { ShareIntake.Stream(it, "image/png") }), cache, opener, "x")
    assertEquals(1, r.items.size)
    assertEquals(3, r.unreadable)
    assertEquals(1, r.stage!!.list()!!.size)                    // no half-written leftovers
  }

  @Test fun aStreamOverTheLimitIsSkippedNotCutWhetherTheProviderSaysSoOrNot() {
    val opener = FakeOpener()
    opener.meta["content://p/declared"] = ShareIntake.Meta("v.mp4", 30L * 1024 * 1024, "video/mp4")
    opener.bytes["content://p/declared"] = byteArrayOf(1)
    opener.bytes["content://p/silent"] = ByteArray((ShareIntake.MAX_BYTES + 1).toInt())
    val r = ShareIntake.intake(input(streams = listOf(ShareIntake.Stream("content://p/declared", null), ShareIntake.Stream("content://p/silent", null))),
      cache, opener, "x")
    assertTrue(r.items.isEmpty())
    assertEquals(2, r.tooLarge)
    assertFalse("the declared one is never opened", "content://p/declared" in opener.opened)
    assertNull("an empty staging directory is removed", r.stage)
  }

  @Test fun aHangingProviderTimesOutAndTheRestStillArrive() {
    val opener = FakeOpener()
    opener.hang += "content://slow/1"
    opener.bytes["content://p/2"] = byteArrayOf(2)
    val started = System.nanoTime()
    val r = ShareIntake.intake(input(streams = listOf(ShareIntake.Stream("content://slow/1", null), ShareIntake.Stream("content://p/2", null))),
      cache, opener, "x", timeoutMs = 300)
    val tookMs = (System.nanoTime() - started) / 1_000_000
    opener.release.countDown()
    assertEquals(1, r.unreadable)
    assertEquals(1, r.items.size)
    assertTrue("waited $tookMs ms", tookMs < 3_000)
  }

  @Test fun providerNamesCannotEscapeTheStagingDirectory() {
    assertEquals("1-passwd", ShareIntake.safeName("../../etc/passwd", 0, "text/plain"))
    assertEquals("2-hidden", ShareIntake.safeName(".hidden", 1, "text/plain"))
    assertEquals("3-a_b_c.txt", ShareIntake.safeName("a:b*c.txt", 2, "text/plain"))
    assertEquals("4-shared-4.jpg", ShareIntake.safeName("   ", 3, "image/jpeg"))
    assertEquals("5-shared-5.pdf", ShareIntake.safeName(null, 4, "application/pdf"))
  }

  @Test fun staleStagingDirectoriesAreSwept() {
    val stage = File(cache, "fusion-share")
    val old = File(stage, "old").apply { mkdirs(); File(this, "x").writeText("x") }
    val fresh = File(stage, "fresh").apply { mkdirs() }
    val now = System.currentTimeMillis()
    old.setLastModified(now - ShareIntake.STALE_MS - 1_000)
    ShareIntake.sweepStale(cache, now)
    assertFalse(old.exists())
    assertTrue(fresh.exists())
  }

  @Test fun theCardsTitleForManyFilesAndTheSaveArguments() {
    val files = listOf(ShareIntake.Item.File("/c/1-a.pdf", "1-a.pdf", "application/pdf", 10, "file"),
      ShareIntake.Item.File("/c/2-b.png", "2-b.png", "image/png", 10, "image"))
    assertEquals("files", ShareIntake.target(files, null, "文件").kind)
    val args = EntryDestinations.saveArgs(files[0], null, "  read later ", "com.files", "文件")
    assertEquals("file", args.getString("kind"))
    assertEquals("/c/1-a.pdf", args.getString("path"))
    assertEquals("a.pdf", args.getString("name"))
    assertEquals("read later", args.getString("note"))
    val link = EntryDestinations.saveArgs(ShareIntake.Item.Link("https://a.example", null, null), "Title", "", null, null)
    assertEquals("link", link.getString("kind"))
    assertEquals("Title", link.getString("title"))
    assertFalse("an empty note is not sent", link.has("note"))
  }
}
