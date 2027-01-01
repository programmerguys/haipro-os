package org.agentos.agent.home.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.agentos.agent.live.data.LiveSettings
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Reads replies with Fish Audio while the phone is online. It never retries: whatever goes wrong ends the reply with
 * [SpeechTracks.End.Failed], and the phone's own voice reads the rest. Main thread only.
 */
@RequiresApi(26)
internal class FishSpeech(
  context: Context,
  private val settings: LiveSettings,
  private val onSpeaking: (Boolean) -> Unit,
  private val onEnd: (SpeechTracks.End) -> Unit,
  /** The server did not accept the key of this [account]. */
  private val onRefused: (Long) -> Unit,
  private val server: String = "https://api.fish.audio",
) : SpeechTracks.Online {
  private val app = context.applicationContext
  private val main = Handler(Looper.getMainLooper())
  private val audio = app.getSystemService(AudioManager::class.java)
  private var current: FishReply? = null
  private val audible = mutableSetOf<FishReply>()
  private var focus: AudioFocusRequest? = null
  private var key = 0L to ""

  override val account: Long
    get() = settings.current.run { if (speechVoice.fishId != null && connected()) fishKeySavedAt else 0L }

  private fun connected() = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null

  /** Opens the connection before the first reply needs it, and finds out early when the key is not accepted. */
  fun warm() {
    val account = account
    if (account == 0L) return
    val request = Request.Builder().url("$server/apikey/self").header("Authorization", "Bearer ${key(account) ?: return}").build()
    http.newCall(request).enqueue(object : Callback {
      override fun onFailure(call: Call, e: IOException) = Unit
      override fun onResponse(call: Call, response: Response) {
        val code = response.use { it.body?.bytes(); it.code }
        if (code == 401) main.post { onRefused(account) }
      }
    })
  }

  private fun key(account: Long): String? {
    if (key.first != account) key = account to settings.fishKey().orEmpty()
    return key.second.ifEmpty { null }
  }

  override fun start(text: String) {
    stop()
    val voice = settings.current.speechVoice.fishId
    val secret = key(settings.current.fishKeySavedAt)
    if (voice == null || secret == null) {
      main.post { onEnd(SpeechTracks.End.Failed("KEY_UNREADABLE", 0, account = true)) }
      return
    }
    val started = SystemClock.elapsedRealtime()
    lateinit var reply: FishReply
    reply = FishReply(http.newCall(request(server, secret, voice, text)), { main.post(it) }, object : FishReply.Sound {
      override fun open(): FishReply.Speaker? {
        if (current !== reply || !takeFocus()) return null
        Log.i(TAG, "speech: online voice ready in ${SystemClock.elapsedRealtime() - started} ms")
        val speaker = try { TrackSpeaker() } catch (e: RuntimeException) {
          if (audible.isEmpty()) releaseFocus()
          throw e
        }
        audible += reply
        onSpeaking(true)
        return speaker
      }

      override fun silent() {
        audible -= reply
        if (audible.isNotEmpty()) return
        releaseFocus()
        onSpeaking(false)
      }

      override fun ended(end: SpeechTracks.End) {
        if (current !== reply) return
        current = null
        Log.i(TAG, "speech: online voice ended, ${reply.delivery}")
        onEnd(end)
      }
    }, whole = settings.current.fishWhole)
    current = reply
    reply.start()
  }

  override fun stop() {
    val reply = current ?: return
    current = null
    reply.stop()
  }

  /** The same claim the Audio Engine makes for its voices: music pauses and comes back. */
  private fun takeFocus(): Boolean {
    if (focus != null) return true
    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(ATTRIBUTES)
      .setOnAudioFocusChangeListener({ change ->
        // A notification only asks others to be quieter. The reply goes on.
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) lostFocus()
      }, main).build()
    if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
    focus = request
    return true
  }

  private fun lostFocus() {
    releaseFocus()
    if (current == null) return
    stop()
    onEnd(SpeechTracks.End.Interrupted)
  }

  private fun releaseFocus() {
    focus?.let(audio::abandonAudioFocusRequest)
    focus = null
  }

  /** Silence behind the last sample pushes a short rest over the track's start threshold, which would otherwise never play. */
  private class TrackSpeaker : FishReply.Speaker {
    private val capacity = maxOf(
      FishReply.RATE / 5 * 2,
      AudioTrack.getMinBufferSize(FishReply.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
    )
    private val track = AudioTrack.Builder().setAudioAttributes(ATTRIBUTES)
      .setAudioFormat(
        AudioFormat.Builder().setSampleRate(FishReply.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
      )
      .setBufferSizeInBytes(capacity).setTransferMode(AudioTrack.MODE_STREAM).build()
    private var written = 0L
    @Volatile private var stopped = false

    init {
      check(track.state == AudioTrack.STATE_INITIALIZED)
      track.play()
    }

    override fun write(pcm: ByteArray): Boolean {
      var at = 0
      while (at < pcm.size && !stopped) {
        val count = track.write(pcm, at, pcm.size - at, AudioTrack.WRITE_BLOCKING)
        if (count <= 0) return false
        at += count
      }
      return !stopped
    }

    override fun drain(frames: Long) {
      write(ByteArray(capacity))
      val deadline = SystemClock.elapsedRealtime() + DRAIN_MS
      while (!stopped && (track.playbackHeadPosition.toLong() and 0xffffffffL) < frames && SystemClock.elapsedRealtime() < deadline)
        Thread.sleep(15)
    }

    override fun stop() {
      stopped = true
      runCatching {
        track.pause()
        track.flush()
      }
    }

    override fun release() = track.release()
  }

  companion object {
    private const val TAG = "TakuLive"
    private const val MODEL = "s2-pro"
    private const val DRAIN_MS = 3_000L
    private val JSON = "application/json".toMediaType()
    private val ATTRIBUTES: AudioAttributes by lazy {
      AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }

    /** Shared, so the next session finds the connection open. The ping keeps proxies from dropping it between replies. */
    private val http by lazy { OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build() }

    internal fun request(server: String, key: String, voice: String, text: String): Request =
      Request.Builder().url("$server/v1/tts").header("Authorization", "Bearer $key").header("model", MODEL)
        .post(
          JSONObject().put("text", text).put("reference_id", voice).put("format", "pcm").put("sample_rate", FishReply.RATE)
            .put("latency", "low").toString().toByteArray().toRequestBody(JSON),
        ).build()
  }
}

/** One online reply: a 16-bit mono stream that is played while it still arrives, or only once it is [whole]. */
internal class FishReply(
  private val call: Call,
  private val main: Executor,
  private val sound: Sound,
  private val whole: Boolean = false,
  private val firstMs: Long = if (whole) WHOLE_STALL_MS else FIRST_MS,
  private val stallMs: Long = if (whole) WHOLE_STALL_MS else STALL_MS,
  private val wholeMs: Long = WHOLE_MS,
) {
  /** Called on [main]. */
  interface Sound {
    /** Before the first sample. Null when the reply may not be heard any more, an exception when the speaker fails. */
    fun open(): Speaker?
    fun ended(end: SpeechTracks.End)
    /** After [open], once the room is quiet again. */
    fun silent()
  }

  /** Used by the reply's own thread, except for [stop]. */
  interface Speaker {
    /** Blocks while enough is waiting to be played. False once it cannot play any more. */
    fun write(pcm: ByteArray): Boolean
    /** Returns when the first [frames] written have been played. */
    fun drain(frames: Long)
    /** Silence at once, and any blocked call returns. Any thread. */
    fun stop()
    fun release()
  }

  private sealed interface Block
  private class Pcm(val bytes: ByteArray) : Block
  private object Done : Block
  private class Broken(val reason: String, val account: Boolean = false) : Block

  private val blocks = LinkedBlockingQueue<Block>()
  @Volatile private var stopped = false
  @Volatile private var speaker: Speaker? = null
  private val asked = System.nanoTime()

  /** For the log: how much sound the connection had delivered, and when. */
  @Volatile var delivery = "nothing arrived"
    private set

  private fun arrived(bytes: Int, state: String) {
    delivery = "${played(bytes / 2L)} ms of sound arrived within ${(System.nanoTime() - asked) / 1_000_000} ms, $state"
  }

  fun start() {
    call.enqueue(object : Callback {
      override fun onFailure(call: Call, e: IOException) { blocks.put(Broken("NO_CONNECTION")) }
      override fun onResponse(call: Call, response: Response) = response.use(::receive)
    })
    Thread(::play, "taku-live-online-voice").start()
  }

  /** Cancels the request and silences the speaker. [Sound.ended] is not called after this. */
  fun stop() {
    stopped = true
    call.cancel()
    speaker?.stop()
    blocks.put(Done)
  }

  private fun receive(response: Response) {
    if (!response.isSuccessful) return blocks.put(Broken("HTTP_${response.code}", response.code in ACCOUNT_ERRORS))
    val body = response.body
    if (body == null || body.contentType()?.subtype?.contains("json") == true) return blocks.put(Broken("NOT_AUDIO"))
    try {
      val source = body.source()
      val buffer = ByteArray(BLOCK_BYTES)
      var total = 0
      var held = 0
      while (total < MAX_BYTES) {
        val count = source.read(buffer, held, buffer.size - held)
        if (count < 0) break
        val size = held + count
        // A sample may be split between two reads.
        held = size and 1
        if (size > held) blocks.put(Pcm(buffer.copyOf(size - held)))
        if (held == 1) buffer[0] = buffer[size - 1]
        total += count
        arrived(total, "so far")
      }
      blocks.put(Done)
      arrived(total, "complete")
    } catch (_: IOException) {
      blocks.put(Broken("STREAM_BROKEN"))
    }
  }

  /** A short lead bridges the gaps of a slow connection, if they are short too. */
  private fun lead(): ArrayDeque<Block> {
    val ready = ArrayDeque<Block>()
    val due = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(firstMs)
    var lead = 0
    while (lead < LEAD_BYTES) {
      val next = blocks.poll(due - System.nanoTime(), TimeUnit.NANOSECONDS) ?: break
      ready += next
      lead += (next as? Pcm)?.bytes?.size ?: LEAD_BYTES
    }
    if (ready.isEmpty()) ready += Broken("TIMEOUT")
    return ready
  }

  /** Everything, or only why it did not come. Nothing has been heard then, so one voice reads the whole reply: the phone's. */
  private fun whole(): ArrayDeque<Block> {
    val ready = ArrayDeque<Block>()
    val due = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wholeMs)
    var patience = firstMs
    while (ready.lastOrNull() != Done) {
      val wait = minOf(TimeUnit.MILLISECONDS.toNanos(patience), due - System.nanoTime())
      val next = blocks.poll(wait, TimeUnit.NANOSECONDS) ?: Broken("TIMEOUT")
      if (next is Broken) return ArrayDeque(listOf(next))
      ready += next
      patience = stallMs
    }
    return ready
  }

  private fun play() {
    val ready = if (whole) whole() else lead()
    var frames = 0L
    var end: SpeechTracks.End? = null
    while (end == null && !stopped) {
      when (val next = ready.removeFirstOrNull() ?: blocks.poll(stallMs, TimeUnit.MILLISECONDS) ?: Broken("TIMEOUT")) {
        is Pcm -> {
          val out = try { speaker ?: open() } catch (_: ExecutionException) {
            end = SpeechTracks.End.Failed("PLAYBACK_FAILED", 0)
            continue
          }
          if (out == null) end = SpeechTracks.End.Interrupted
          else if (out.write(next.bytes)) frames += next.bytes.size / 2
          else end = SpeechTracks.End.Failed("PLAYBACK_FAILED", played(frames))
        }
        Done -> if (frames == 0L) end = SpeechTracks.End.Failed("EMPTY", 0) else {
          speaker?.drain(frames)
          end = SpeechTracks.End.Played
        }
        is Broken -> {
          // What arrived is still worth hearing, and tells where the phone's voice has to take over.
          speaker?.drain(frames)
          end = SpeechTracks.End.Failed(next.reason, played(frames), next.account)
        }
      }
    }
    call.cancel()
    val result = end
    if (result != null) main.execute { if (!stopped) sound.ended(result) }
    val out = speaker ?: return
    out.release()
    Thread.sleep(SpeechFlow.TAIL_MS)
    main.execute(sound::silent)
  }

  /** On the main thread, so the microphone is already muted when the first sample is written. */
  private fun open(): Speaker? {
    val task = FutureTask { if (stopped) null else sound.open().also { speaker = it } }
    main.execute(task)
    return task.get()
  }

  private fun played(frames: Long) = frames * 1000 / RATE

  companion object {
    const val RATE = 24_000
    /**
     * From the request to the first sample. Through the proxy of a phone in China the connection alone took a second
     * and the first sound one to two more, so a shorter wait would mostly mean the phone's own voice.
     */
    const val FIRST_MS = 3_000L
    /** Silence in the middle of a reply. Gaps of more than a second were measured on the same phone. */
    const val STALL_MS = 3_000L
    /** A gap in the download of a whole reply is not heard, so it may be longer. */
    const val WHOLE_STALL_MS = 5_000L
    /**
     * A whole reply that takes longer is read by the phone's own voice: the user only notices silence. On the same phone
     * 5 s of sound took 2 to 6 s to arrive.
     */
    const val WHOLE_MS = 15_000L
    /** 300 ms. */
    const val LEAD_BYTES = RATE * 2 * 3 / 10
    private const val BLOCK_BYTES = 4_096
    /** Replies are cut at [SpeechText.MAX_MS]; much more sound than that is a voice running wild. */
    private const val MAX_BYTES = RATE * 2 * 60
    /** Not accepted, no credit, not allowed: trying the same key again cannot help. */
    private val ACCOUNT_ERRORS = setOf(401, 402, 403)
  }
}
