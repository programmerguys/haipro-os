package org.agentos.agent.home

import okhttp3.OkHttpClient
import org.agentos.agent.home.assistant.FishReply
import org.agentos.agent.home.assistant.FishSpeech
import org.agentos.agent.home.assistant.SpeechTracks
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** [FishReply] against a real socket: what is played, when, and how each failure ends. */
class TakuLiveOnlineSpeechTest {
  private class Received(val line: String, val headers: Map<String, String>, val body: String)

  /** One request at a time, answered by [answer] with raw HTTP. */
  private class Server(private val answer: (Socket, OutputStream) -> Unit) {
    private val socket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val url = "http://127.0.0.1:${socket.localPort}"
    val requests = LinkedBlockingQueue<Received>()
    val errors = LinkedBlockingQueue<Throwable>()

    init {
      thread(isDaemon = true) {
        while (!socket.isClosed) {
          val client = runCatching { socket.accept() }.getOrNull() ?: break
          client.use { runCatching { requests.put(read(it.getInputStream())); answer(it, it.getOutputStream()) }.onFailure(errors::put) }
        }
      }
    }

    private fun read(input: InputStream): Received {
      val head = ByteArrayOutputStream()
      while (!head.toString("US-ASCII").endsWith("\r\n\r\n")) head.write(input.read().also { check(it >= 0) })
      val lines = head.toString("US-ASCII").trim().split("\r\n")
      val headers = lines.drop(1).associate { it.substringBefore(":").lowercase() to it.substringAfter(":").trim() }
      val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
      var at = 0
      while (at < body.size) at += input.read(body, at, body.size - at).also { check(it > 0) }
      return Received(lines[0], headers, body.toString(Charsets.UTF_8))
    }

    fun close() = socket.close()
  }

  private class FakeSpeaker : FishReply.Speaker {
    val heard = ByteArrayOutputStream()
    val writes = LinkedBlockingQueue<Int>()
    val log = LinkedBlockingQueue<String>()
    @Volatile var works = true
    override fun write(pcm: ByteArray): Boolean {
      if (!works) return false
      synchronized(heard) { heard.write(pcm) }
      writes.put(pcm.size)
      return true
    }
    override fun drain(frames: Long) { log.put("drain $frames") }
    override fun stop() { log.put("stop") }
    override fun release() { log.put("release") }
    fun bytes() = synchronized(heard) { heard.toByteArray() }
  }

  private val main = Executors.newSingleThreadExecutor()
  private val http = OkHttpClient()
  private val speaker = FakeSpeaker()
  private val ends = LinkedBlockingQueue<SpeechTracks.End>()
  private val silent = CountDownLatch(1)
  private var server: Server? = null

  @After fun close() {
    server?.close()
    main.shutdownNow()
    http.dispatcher.executorService.shutdownNow()
  }

  private fun reply(url: String, open: () -> FishReply.Speaker? = { speaker }, firstMs: Long = 1_000, stallMs: Long = 1_500,
    whole: Boolean = false, wholeMs: Long = 5_000) =
    FishReply(http.newCall(FishSpeech.request(url, "test-key-0000", "voice-id", "你好。")), main, object : FishReply.Sound {
      override fun open() = open()
      override fun ended(end: SpeechTracks.End) = ends.put(end)
      override fun silent() = silent.countDown()
    }, whole, firstMs, stallMs, wholeMs).also { it.start() }

  private fun serve(answer: (Socket, OutputStream) -> Unit) = Server(answer).also { server = it }.url

  private fun end(): SpeechTracks.End = checkNotNull(ends.poll(5, TimeUnit.SECONDS)) { "the reply never ended" }

  private fun failed() = end() as SpeechTracks.End.Failed

  private fun OutputStream.head(status: String = "200 OK", type: String = "audio/pcm", extra: String = "Transfer-Encoding: chunked") {
    write("HTTP/1.1 $status\r\nContent-Type: $type\r\n$extra\r\n\r\n".toByteArray())
    flush()
  }

  private fun OutputStream.chunk(bytes: ByteArray) {
    write("${bytes.size.toString(16)}\r\n".toByteArray() + bytes + "\r\n".toByteArray())
    flush()
  }

  private fun pcm(size: Int, from: Int = 0) = ByteArray(size) { (it + from).toByte() }

  @Test fun theRequestAsksForThePcmStreamOfTheChosenVoice() {
    val url = serve { _, out -> out.head(); out.chunk(pcm(4)); out.chunk(ByteArray(0)) }
    reply(url)
    end()
    val request = server!!.requests.poll(1, TimeUnit.SECONDS)!!
    assertEquals("POST /v1/tts HTTP/1.1", request.line)
    assertEquals("Bearer test-key-0000", request.headers["authorization"])
    assertEquals("s2-pro", request.headers["model"])
    assertEquals("application/json", request.headers["content-type"])
    val body = JSONObject(request.body)
    assertEquals("你好。", body.getString("text"))
    assertEquals("voice-id", body.getString("reference_id"))
    assertEquals("pcm", body.getString("format"))
    assertEquals(FishReply.RATE, body.getInt("sample_rate"))
  }

  @Test fun theFirstSamplesPlayWhileTheRestIsStillBeingMade() {
    val heardFirst = CountDownLatch(1)
    val url = serve { _, out ->
      out.head()
      out.chunk(pcm(FishReply.LEAD_BYTES))
      check(heardFirst.await(5, TimeUnit.SECONDS))
      out.chunk(pcm(960, FishReply.LEAD_BYTES))
      out.chunk(ByteArray(0))
    }
    reply(url, firstMs = 4_000)
    assertNotNull("heard well before the time limit", speaker.writes.poll(2, TimeUnit.SECONDS))
    assertTrue("the reply must still be open", ends.isEmpty())
    heardFirst.countDown()
    assertEquals(SpeechTracks.End.Played, end())
    assertArrayEquals(pcm(FishReply.LEAD_BYTES + 960), speaker.bytes())
    assertEquals(listOf("drain ${FishReply.LEAD_BYTES / 2 + 480}", "release"), listOf(speaker.log.take(), speaker.log.take()))
    assertTrue("the microphone has to come back", silent.await(5, TimeUnit.SECONDS))
  }

  @Test fun aWholeReplyIsNotHeardBeforeItsLastSampleHasArrived() {
    val finish = CountDownLatch(1)
    val url = serve { _, out ->
      out.head()
      for (block in 0 until 5) {
        out.chunk(pcm(FishReply.LEAD_BYTES, block))
        Thread.sleep(60)
      }
      check(finish.await(5, TimeUnit.SECONDS))
      out.chunk(ByteArray(0))
    }
    var opened = 0
    reply(url, { opened++; speaker }, whole = true)
    assertNull("1.5 s of sound are there, but not all of it", speaker.writes.poll(800, TimeUnit.MILLISECONDS))
    assertEquals("the microphone stays open and other sound goes on", 0, opened)
    finish.countDown()
    assertEquals(SpeechTracks.End.Played, end())
    assertArrayEquals((0 until 5).map { pcm(FishReply.LEAD_BYTES, it) }.reduce(ByteArray::plus), speaker.bytes())
    assertEquals(listOf("drain ${FishReply.LEAD_BYTES * 5 / 2}", "release"), listOf(speaker.log.take(), speaker.log.take()))
    assertEquals(1, opened)
    assertTrue("the microphone has to come back", silent.await(5, TimeUnit.SECONDS))
  }

  @Test fun stoppingAWholeReplyEndsTheDownloadAndPlaysNothing() {
    val half = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val url = serve { socket, out ->
      out.head()
      out.chunk(pcm(FishReply.LEAD_BYTES * 2))
      half.countDown()
      runCatching { socket.getInputStream().read() }
      closed.countDown()
    }
    var opened = false
    val reply = reply(url, { opened = true; speaker }, whole = true)
    assertTrue(half.await(5, TimeUnit.SECONDS))
    Thread.sleep(100)
    reply.stop()
    assertTrue("the request must be cancelled at once", closed.await(1, TimeUnit.SECONDS))
    assertNull("a stopped reply is not read by the other voice", ends.poll(300, TimeUnit.MILLISECONDS))
    assertFalse(opened)
    assertTrue(speaker.bytes().isEmpty())
  }

  @Test fun aWholeReplyThatDoesNotCompleteIsLeftToTheOtherVoiceFromTheStart() {
    fun hang(socket: Socket) { runCatching { socket.getInputStream().read() } }
    val answers = listOf<Pair<(Socket, OutputStream) -> Unit, String>>(
      { _: Socket, out: OutputStream -> out.head(); out.chunk(pcm(FishReply.RATE)) } to "STREAM_BROKEN",
      { socket: Socket, out: OutputStream -> out.head(); out.chunk(pcm(FishReply.RATE)); hang(socket) } to "TIMEOUT",
      { socket: Socket, out: OutputStream -> out.head(); hang(socket) } to "TIMEOUT",
      // Always something, never the end.
      { _: Socket, out: OutputStream -> out.head(); repeat(200) { out.chunk(pcm(960)); Thread.sleep(20) } } to "TIMEOUT",
    )
    for ((index, answer) in answers.withIndex()) {
      val url = serve(answer.first)
      val started = System.nanoTime()
      reply(url, firstMs = 400, stallMs = 400, whole = true, wholeMs = 900)
      val end = failed()
      assertEquals("$index", answer.second, end.reason)
      assertEquals("nothing was heard, so nothing is left out or read twice", 0L, end.playedMs)
      assertTrue("it must not keep the user waiting", (System.nanoTime() - started) / 1_000_000 < 1_800)
      server?.close()
    }
    assertTrue(speaker.bytes().isEmpty())
  }

  @Test fun aSampleSplitBetweenTwoPacketsStaysWhole() {
    val url = serve { _, out ->
      out.head()
      var at = 0
      for (size in listOf(3, 1, 5, 7)) {
        out.chunk(pcm(size, at))
        at += size
        Thread.sleep(40)
      }
      out.chunk(ByteArray(0))
    }
    reply(url)
    assertEquals(SpeechTracks.End.Played, end())
    assertArrayEquals(pcm(16), speaker.bytes())
    assertTrue(speaker.writes.all { it % 2 == 0 })
  }

  @Test fun stoppingClosesTheStreamAndSilencesTheSpeakerAtOnce() {
    val closed = CountDownLatch(1)
    val url = serve { socket, out ->
      out.head()
      out.chunk(pcm(960))
      // The client must hang up: this read ends only then.
      runCatching { socket.getInputStream().read() }
      closed.countDown()
    }
    val reply = reply(url)
    assertEquals(960, speaker.writes.poll(5, TimeUnit.SECONDS))
    reply.stop()
    assertEquals("stop", speaker.log.poll(1, TimeUnit.SECONDS))
    assertTrue("the request must be cancelled", closed.await(2, TimeUnit.SECONDS))
    assertTrue(silent.await(2, TimeUnit.SECONDS))
    assertNull("a stopped reply is not read by the other voice", ends.poll(200, TimeUnit.MILLISECONDS))
  }

  @Test fun stoppingBeforeTheFirstSampleNeverOpensTheSpeaker() {
    val asked = CountDownLatch(1)
    val url = serve { socket, _ -> asked.countDown(); runCatching { socket.getInputStream().read() } }
    var opened = false
    val reply = reply(url, { opened = true; speaker })
    assertTrue(asked.await(5, TimeUnit.SECONDS))
    reply.stop()
    assertNull(ends.poll(300, TimeUnit.MILLISECONDS))
    assertFalse(opened)
  }

  @Test fun aServerThatDoesNotStartInTimeIsGivenUp() {
    val url = serve { socket, out -> out.head(); runCatching { socket.getInputStream().read() } }
    val started = System.nanoTime()
    reply(url, firstMs = 300)
    val end = failed()
    val waited = (System.nanoTime() - started) / 1_000_000
    assertEquals("TIMEOUT", end.reason)
    assertEquals(0L, end.playedMs)
    assertTrue("waited $waited ms", waited in 250..2_000)
  }

  @Test fun aSlowStartPlaysWhatThereIsInsteadOfWaitingForTheLead() {
    val url = serve { socket, out -> out.head(); out.chunk(pcm(960)); runCatching { socket.getInputStream().read() } }
    reply(url, firstMs = 300, stallMs = 300)
    val end = failed()
    assertEquals("TIMEOUT", end.reason)
    assertEquals(20L, end.playedMs)
  }

  @Test fun anErrorStatusEndsTheReplyAndOnlyAccountErrorsCondemnTheKey() {
    var status = 0
    val url = serve { _, out -> out.head("$status Error", "application/json", "Content-Length: 2\r\nConnection: close"); out.write("{}".toByteArray()) }
    for ((code, account) in listOf(400 to false, 401 to true, 402 to true, 403 to true, 429 to false, 500 to false, 503 to false)) {
      status = code
      reply(url)
      val end = failed()
      assertEquals("HTTP_$code", end.reason)
      assertEquals("$code", account, end.account)
      assertEquals(0L, end.playedMs)
    }
    assertTrue(speaker.bytes().isEmpty())
  }

  @Test fun aBrokenStreamPlaysWhatArrivedAndSaysHowMuchThatWas() {
    // 200 ms of sound, then the connection drops in the middle of the chunked body.
    val url = serve { _, out -> out.head(); out.chunk(pcm(FishReply.RATE * 2 / 5)) }
    reply(url)
    val end = failed()
    assertEquals("STREAM_BROKEN", end.reason)
    assertEquals(200L, end.playedMs)
    assertEquals("drain ${FishReply.RATE / 5}", speaker.log.take())
  }

  @Test fun aStreamThatStallsIsGivenUpToo() {
    val url = serve { socket, out -> out.head(); out.chunk(pcm(FishReply.RATE / 5)); runCatching { socket.getInputStream().read() } }
    reply(url, stallMs = 250)
    val end = failed()
    assertEquals("TIMEOUT", end.reason)
    assertEquals(100L, end.playedMs)
  }

  @Test fun anAnswerWithoutSoundIsAFailure() {
    var json = false
    val url = serve { _, out ->
      if (json) out.head(type = "application/json") else out.head()
      if (json) out.chunk("{\"a\":1}".toByteArray())
      out.chunk(ByteArray(0))
    }
    reply(url)
    assertEquals("EMPTY", failed().reason)
    json = true
    reply(url)
    assertEquals("NOT_AUDIO", failed().reason)
  }

  @Test fun noServerIsAFailureWithoutWaitingForTheTimeout() {
    val url = serve { _, _ -> }
    server!!.close()
    reply(url, firstMs = 4_000)
    assertEquals("NO_CONNECTION", failed().reason)
  }

  @Test fun aBusyOrBrokenSpeakerEndsTheReply() {
    val url = serve { _, out -> out.head(); out.chunk(pcm(960)); out.chunk(ByteArray(0)) }
    reply(url, { null })
    assertEquals("another app keeps the speaker", SpeechTracks.End.Interrupted, end())
    reply(url, { throw IllegalStateException("no track") })
    assertEquals("PLAYBACK_FAILED", failed().reason)
    speaker.works = false
    reply(url)
    assertEquals("PLAYBACK_FAILED", failed().reason)
  }
}
