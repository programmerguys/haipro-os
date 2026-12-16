package org.agentos.agent.home.assistant

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.colonelpanic8.freefall.data.FreefallSettings
import org.agentos.audio.AudioClient
import org.json.JSONObject

/**
 * Reads Taku Live's replies aloud with the Audio Engine's local voices, or with Fish Audio when the user chose one of its
 * voices, saved a key and the phone is online. The local voice is the bilingual one, or on an Engine without it the one
 * saved in Taku Audio → Local reading. The speed is Taku Live's own setting. Nothing here records:
 * `interruptible` is never set, so the Engine's SPEAK session has no microphone. Main thread only.
 */
internal class TakuLiveVoice(context: Context, settings: FreefallSettings, onSpeaking: (Boolean) -> Unit) {
  private val app = context.applicationContext
  private val main = Handler(Looper.getMainLooper())
  private var client: AudioClient? = null
  private var openRequest = ""
  private var probeRequest = ""
  private var loadRequest = ""
  private var session = ""

  private val flow: SpeechFlow = SpeechFlow(engineVersion(app) >= BILINGUAL_ENGINE, object : SpeechFlow.Engine {
    override fun connect() = this@TakuLiveVoice.connect()
    override fun disconnect() = release()
    override fun probe() = send {
      probeRequest = it.call("audio.capabilities", JSONObject().put("purpose", "SPEAK").put("language", "zh-CN"))
    }
    override fun open(language: String, bilingual: Boolean) = send {
      session = ""
      val request = JSONObject().put("purpose", "SPEAK").put("language", language).put("speed", settings.current.speechSpeed)
      openRequest = it.open(if (bilingual) request.put("voiceId", BILINGUAL_VOICE) else request)
    }
    override fun append(index: Long, text: String) = send { it.append(session, index, text) }
    override fun finish() = send { it.finish(session) }
    override fun cancel() = send { it.cancel(session) }
    override fun speaking(active: Boolean) = tracks.localSpeaking(active)
    override fun wake(delayMs: Long?) {
      main.removeCallbacks(timer)
      if (delayMs != null) main.postDelayed(timer, delayMs)
    }
  })
  private val timer = Runnable { flow.timeout() }
  private val online: FishSpeech? = if (Build.VERSION.SDK_INT < 26) null else FishSpeech(
    app,
    settings,
    onSpeaking = { tracks.onlineSpeaking(it) },
    onEnd = { tracks.ended(it) },
    onRefused = { tracks.refused(it) },
  )
  private val tracks: SpeechTracks = SpeechTracks(online, flow, SystemClock::elapsedRealtime, onSpeaking) { problem ->
    // Reason codes only: never the reply or the key.
    Log.i("TakuLive", "speech: online voice ${problem?.let { "failed ($it), the phone's voice takes over" } ?: "works"}")
    settings.setFishProblem(problem)
  }

  init {
    // Both take longer than a short reply to get going; have them up before the first one.
    if (unavailable(app) == null) flow.warm()
    if (Build.VERSION.SDK_INT >= 26) online?.warm()
  }

  /** Null when queued, else a short reason for the model. A later failure shows up in the next call. */
  fun say(text: String): String? = unavailable(app) ?: tracks.say(text)

  fun stop() = tracks.stop()

  /**
   * The user talks over the reply: listen to them now, not once the speaker's last sound has faded. False when the
   * phone's own voice is reading, which always finishes. On a Pixel 9 its echo is as loud and as long as a person, so
   * the microphone cannot tell them apart.
   */
  fun interrupt(): Boolean = tracks.interrupt()

  fun close() = tracks.close()

  private fun connect() {
    release()
    lateinit var next: AudioClient
    next = AudioClient(app, object : AudioClient.Listener {
      override fun connected() {
        if (client !== next) return
        flow.connected()
        keepLoaded()
      }
      override fun failed(message: String) { if (client === next) flow.lost() }
      override fun event(event: String) {
        if (client === next) runCatching { handle(JSONObject(event)) }.onFailure { flow.lost() }
      }
    })
    client = next
    runCatching { next.connect() }.onFailure { main.post { if (client === next) flow.lost() } }
  }

  private fun release() {
    val old = client ?: return
    client = null
    openRequest = ""
    probeRequest = ""
    loadRequest = ""
    session = ""
    // The Engine cancels every session of a closed connection.
    runCatching { old.close() }
  }

  /**
   * The Engine loads the bilingual voice now and keeps it while this connection lives. Loading takes longer than reading,
   * and replies are minutes apart. The answer is ignored: an older Engine loads the voice with the first reply.
   */
  private fun keepLoaded() = send {
    loadRequest = it.call("audio.speech.prepare", JSONObject().put("language", "zh-CN").put("voiceId", BILINGUAL_VOICE))
  }

  /** The Engine may have died since its last event. The flow hears about it after its current step. */
  private fun send(request: (AudioClient) -> Unit) {
    val current = client ?: return
    runCatching { request(current) }.onFailure { main.post { if (client === current) flow.lost() } }
  }

  private fun handle(message: JSONObject) {
    if (message.optString("type") == "response") {
      val id = message.optString("id")
      if (id == loadRequest) return
      val error = message.optJSONObject("error")?.optString("code").takeUnless { message.optBoolean("ok") }
      when {
        id == probeRequest -> {
          flow.probed(error ?: blockedBy(message.getJSONObject("result")))
          tracks.checked()
        }
        error != null -> flow.failed(error)
        id == openRequest -> {
          val result = message.getJSONObject("result")
          session = result.getString("sessionId")
          flow.opened(result.optDouble("speed", 1.0))
        }
      }
      return
    }
    val data = message.optJSONObject("data") ?: return
    if (session.isEmpty() || data.optString("sessionId") != session) return
    when (data.optString("kind")) {
      "Running" -> flow.running()
      "Playback" -> if (data.optString("playbackState") == "chunkComplete") flow.played(data.optLong("chunkIndex"))
      "Closed" -> {
        session = ""
        flow.closed(data.optString("reason"))
      }
    }
  }

  private fun blockedBy(capabilities: JSONObject): String? {
    val row = capabilities.getJSONArray("availability").optJSONObject(0) ?: return "UNSUPPORTED_PROFILE"
    if (row.optBoolean("available")) return null
    return row.optJSONArray("unavailableReasons")?.optString(0)?.ifEmpty { null } ?: "CONFIG_UNAVAILABLE"
  }

  companion object {
    private const val BILINGUAL_VOICE = "zh-CN-local-200"
    private const val BILINGUAL_ENGINE = 3

    @Suppress("DEPRECATION") // longVersionCode needs API 28.
    private fun engineVersion(context: Context): Int =
      runCatching { context.packageManager.getPackageInfo("org.agentos.audio", 0).versionCode }.getOrDefault(0)

    /** Only whether the Engine is installed; its model, policy and lease are checked over Binder. */
    fun unavailable(context: Context): String? =
      if (EngineVoiceInput.available(context)) null else "The speech engine is not installed on this phone."
  }
}

/**
 * Which voice reads what, without Android. A reply starts online when it can. When that fails, the phone's own voice
 * reads the rest of it and whatever was waiting, so replies are neither lost nor out of order.
 */
internal class SpeechTracks(
  private val online: Online?,
  private val local: SpeechFlow,
  private val now: () -> Long,
  private val onSpeaking: (Boolean) -> Unit,
  /** A reason code when an online reply failed, null when one went well again. */
  private val onProblem: (String?) -> Unit,
) {
  interface Online {
    /** Tells one saved key from the next. 0 while there is none, the phone is offline or the user chose the local voice. */
    val account: Long
    /** Replaces the current reply, whose [ended] then never comes. */
    fun start(text: String)
    fun stop()
  }

  sealed interface End {
    object Played : End
    /** Another app took the speaker. */
    object Interrupted : End
    /** [playedMs] were heard before it failed. With [account], this key will not work however often it is tried. */
    class Failed(val reason: String, val playedMs: Long, val account: Boolean = false) : End
  }

  private val waiting = ArrayDeque<SpeechText>()
  private var playing: SpeechText? = null
  private var account = 0L
  private var refusedAccount = 0L
  private var retryAt = 0L
  private var closed = false
  private var onlineSpeaking = false
  private var localSpeaking = false
  private var reported = false

  private fun usable(): Boolean {
    val account = online?.account ?: 0L
    // The phone's voice finishes what it took over first.
    return account != 0L && account != refusedAccount && now() >= retryAt && !local.busy
  }

  fun say(raw: String): String? {
    if (closed) return "The session has ended."
    if (playing == null && !usable()) return local.say(raw)
    val next = SpeechText.of(raw) ?: return SpeechFlow.UNREADABLE
    local.refusal()?.let { return it }
    if (SpeechFlow.full(waiting, next)) return SpeechFlow.BUSY
    waiting.addLast(next)
    if (playing == null) advance()
    return null
  }

  private fun advance() {
    val online = online
    if (waiting.isEmpty()) return
    if (online == null || !usable()) return handOver(emptyList())
    val next = waiting.removeFirst()
    playing = next
    account = online.account
    // The user's voice switch and calls count for this voice too, and only the Engine knows about them.
    local.recheck()
    online.start(next.text)
  }

  private fun handOver(first: List<SpeechText>) {
    val rest = first + waiting
    waiting.clear()
    local.resume(rest)
  }

  fun ended(end: End) {
    val reply = playing ?: return
    playing = null
    when (end) {
      End.Played -> {
        onProblem(null)
        advance()
      }
      End.Interrupted -> waiting.clear()
      is End.Failed -> {
        if (end.account) refusedAccount = account else retryAt = now() + RETRY_MS
        onProblem(end.reason)
        handOver(listOfNotNull(reply.after(end.playedMs)))
      }
    }
  }

  /** The service does not accept the key saved as [account]. */
  fun refused(account: Long) {
    if (closed || account == refusedAccount) return
    refusedAccount = account
    onProblem("HTTP_401")
  }

  /** The Engine answered. A switched-off voice stops at once, whoever is speaking. */
  fun checked() {
    if (playing != null && local.refused) stop()
  }

  fun stop() {
    waiting.clear()
    playing = null
    online?.stop()
    local.stop()
  }

  fun interrupt(): Boolean {
    if (localSpeaking || !onlineSpeaking) return false
    stop()
    report(false)
    return true
  }

  fun close() {
    if (closed) return
    stop()
    closed = true
    local.close()
  }

  fun onlineSpeaking(active: Boolean) {
    onlineSpeaking = active
    report(onlineSpeaking || localSpeaking)
  }

  fun localSpeaking(active: Boolean) {
    localSpeaking = active
    report(onlineSpeaking || localSpeaking)
  }

  private fun report(active: Boolean) {
    if (reported == active) return
    reported = active
    onSpeaking(active)
  }

  companion object {
    /** After a failure the phone's voice reads for this long, instead of every reply waiting for the same timeout. */
    const val RETRY_MS = 30_000L
  }
}

/**
 * The order of one speaking connection, without Android.
 *
 * Each burst of replies is its own Engine session. The Engine loads the model per session but also
 * holds transient audio focus for as long as one is open, which pauses the user's music and ends
 * the session as soon as Taku Live starts a video.
 */
internal class SpeechFlow(private var bilingual: Boolean, private val engine: Engine) {
  interface Engine {
    fun connect()
    fun disconnect()
    fun probe()
    /** With [bilingual], the Engine's Chinese and English voice instead of the saved one. */
    fun open(language: String, bilingual: Boolean)
    fun append(index: Long, text: String)
    fun finish()
    fun cancel()
    fun speaking(active: Boolean)
    /** Call [timeout] after this long, replacing the previous request; null only clears it. */
    fun wake(delayMs: Long?)
  }

  private enum class Phase { OFF, CONNECTING, READY, OPENING, TALKING, TAIL, WAITING, CLOSING, DEAD }

  private var phase = Phase.OFF
  private val queue = ArrayDeque<SpeechText>()
  /** Handed to the Engine, not yet heard to the end. */
  private var current: SpeechText? = null
  /** Why the Engine refused last time, until a probe finds it available again. */
  private var blocked: String? = null
  private var language = ""
  private var speed = 1.0
  private var opened = false
  private var cancelled = false
  private var index = 0L
  var speaking = false
    private set

  /** Something is being read or will be. */
  val busy: Boolean get() = queue.isNotEmpty() || current != null

  /** No voice may speak now, whoever makes it: the user's switch, or another use of the phone's audio. */
  val refused: Boolean get() = blocked in REFUSALS

  fun refusal(): String? {
    val code = blocked?.takeIf { refused } ?: return null
    recheck()
    return problem(code)
  }

  /** Asks the Engine again, for the next call. */
  fun recheck() { if (phase == Phase.READY) engine.probe() else warm() }

  fun warm() { if (phase == Phase.OFF) connect() }

  fun say(raw: String): String? {
    if (phase == Phase.DEAD) return "The session has ended."
    val next = SpeechText.of(raw) ?: return UNREADABLE
    blocked?.let { code ->
      recheck()
      return problem(code)
    }
    if (full(queue, next)) return BUSY
    queue.addLast(next)
    advance()
    return null
  }

  /** Takes over replies that were accepted before. They do not count against the bounds again. */
  fun resume(replies: List<SpeechText>) {
    if (phase == Phase.DEAD) return
    queue.addAll(replies)
    advance()
  }

  fun stop() {
    queue.clear()
    current = null
    when (phase) {
      Phase.OPENING, Phase.TALKING, Phase.TAIL, Phase.WAITING -> cancel()
      else -> Unit
    }
  }

  fun close() {
    if (phase == Phase.DEAD) return
    phase = Phase.DEAD
    queue.clear()
    current = null
    engine.wake(null)
    engine.disconnect()
    speaking(false)
  }

  fun connected() {
    if (phase != Phase.CONNECTING) return
    if (blocked == "ENGINE_LOST") blocked = null
    enter(Phase.READY)
    if (queue.isEmpty()) engine.probe() else advance()
  }

  fun probed(code: String?) {
    // Another reader or a call may hold the Engine for a moment: only report what is true when idle.
    if (phase == Phase.READY) blocked = code
  }

  fun opened(speed: Double) {
    this.speed = speed.takeIf { it > 0 } ?: 1.0
    opened = true
    if (phase == Phase.CLOSING && cancelled) engine.cancel()
  }

  fun running() {
    if (phase != Phase.OPENING) return
    enter(Phase.WAITING, LINGER_MS)
    advance()
  }

  fun played(chunk: Long) {
    if (phase != Phase.TALKING || chunk != index - 1) return
    current = null
    enter(Phase.TAIL, TAIL_MS)
    // The next reply can join only now: the Engine synthesizes it after this one has been played.
    if (queue.firstOrNull()?.let(::fits) == true) advance()
  }

  fun closed(reason: String) {
    when (phase) {
      Phase.CLOSING -> {
        enter(Phase.READY)
        speaking(false)
        advance()
      }
      Phase.OPENING, Phase.TALKING, Phase.TAIL, Phase.WAITING -> ended(reason)
      else -> Unit
    }
  }

  /** The Engine refused a request. */
  fun failed(code: String) {
    when (phase) {
      // An open session keeps the Engine's lease until it is cancelled.
      Phase.OPENING, Phase.TALKING, Phase.TAIL, Phase.WAITING -> if (opened) stop() else ended(code)
      // With a session, Closed still follows.
      Phase.CLOSING -> if (!opened) ended(code)
      else -> Unit
    }
  }

  private fun ended(code: String) {
    val unread = listOfNotNull(current) + queue
    queue.clear()
    current = null
    enter(Phase.READY)
    speaking(false)
    if (bilingual && code in VOICE_FAILURES) {
      // The Engine's other voices use a different model. They read for the rest of this connection.
      bilingual = false
      resume(unread)
      return
    }
    // The user pressed Stop on the Engine's notification, or another app took the speaker.
    if (code == "canceled" || code == "AUDIO_FOCUS_LOST") return
    blocked = code
    engine.probe()
  }

  /** The Engine's process or connection is gone, and its playback with it. */
  fun lost() {
    if (phase == Phase.DEAD) return
    val retry = phase != Phase.CONNECTING && phase != Phase.OFF
    val unread = listOfNotNull(current) + queue
    queue.clear()
    current = null
    if (bilingual && retry && unread.isNotEmpty()) {
      // It may have been this voice's model that crashed or hung. The other one reads them after the reconnect.
      bilingual = false
      queue.addAll(unread)
    }
    engine.disconnect()
    blocked = "ENGINE_LOST"
    enter(Phase.OFF, RECONNECT_MS.takeIf { retry })
    speaking(false)
  }

  fun timeout() {
    when (phase) {
      Phase.OFF -> connect()
      Phase.TAIL -> {
        enter(Phase.WAITING, LINGER_MS)
        speaking(false)
        advance()
      }
      Phase.WAITING -> {
        engine.finish()
        enter(Phase.CLOSING, CLOSE_MS)
      }
      Phase.CLOSING -> if (speaking) {
        enter(Phase.CLOSING, CLOSE_MS)
        speaking(false)
      } else lost()
      Phase.CONNECTING, Phase.OPENING, Phase.TALKING -> lost()
      Phase.READY, Phase.DEAD -> Unit
    }
  }

  private fun advance() {
    val next = queue.firstOrNull() ?: return
    when (phase) {
      Phase.OFF -> connect()
      Phase.READY -> {
        language = if (bilingual) SpeechText.CHINESE else next.language
        opened = false
        cancelled = false
        index = 0
        enter(Phase.OPENING, OPEN_MS)
        engine.open(language, bilingual)
      }
      Phase.TAIL, Phase.WAITING -> if (fits(next)) {
        current = queue.removeFirst()
        enter(Phase.TALKING, (STALL_MS + next.estimateMs * SLOWEST / speed).toLong())
        // The Engine reports playback only after it has written the first samples, which is too late.
        speaking(true)
        engine.append(index++, next.text)
      } else if (phase == Phase.WAITING) {
        engine.finish()
        enter(Phase.CLOSING, CLOSE_MS)
      }
      else -> Unit
    }
  }

  /** The Chinese voices also read English; the English ones cannot read Chinese. The bilingual one is a Chinese voice. */
  private fun fits(next: SpeechText) = language == SpeechText.CHINESE || language == next.language

  private fun cancel() {
    cancelled = true
    if (opened) engine.cancel()
    enter(Phase.CLOSING, if (speaking) TAIL_MS else CLOSE_MS)
  }

  private fun connect() {
    enter(Phase.CONNECTING, CONNECT_MS)
    engine.connect()
  }

  private fun enter(next: Phase, deadlineMs: Long? = null) {
    phase = next
    engine.wake(deadlineMs)
  }

  private fun speaking(active: Boolean) {
    if (speaking == active) return
    speaking = active
    engine.speaking(active)
  }

  companion object {
    const val MAX_WAITING = 3
    const val MAX_WAITING_MS = 60_000L
    /** Played frames have left the mixer, not yet the speaker. */
    const val TAIL_MS = 300L
    /** Follow-up replies within this time skip the model load; the user's music waits as long. */
    const val LINGER_MS = 1_500L
    const val CONNECT_MS = 10_000L
    const val OPEN_MS = 20_000L
    const val CLOSE_MS = 5_000L
    const val RECONNECT_MS = 1_000L
    /** The longest a stuck reply keeps the user from being heard, on top of its own length. */
    const val STALL_MS = 8_000L
    const val SLOWEST = 2.5

    const val UNREADABLE = "There is nothing to read aloud: the voice speaks Chinese and English."
    const val BUSY = "Earlier replies are still being read aloud. Wait, then say only what still matters."
    private val REFUSALS = setOf("RESOURCE_BUSY", "CALL_IN_PROGRESS", "POLICY_DISABLED", "POLICY_REVOKED", "CONSUMER_NOT_AUTHORIZED")
    private val VOICE_FAILURES = setOf("SYNTHESIS_FAILED", "MODEL_MISSING", "UNSUPPORTED_VOICE")

    fun full(waiting: List<SpeechText>, next: SpeechText) =
      waiting.size >= MAX_WAITING || waiting.sumOf { it.estimateMs } + next.estimateMs > MAX_WAITING_MS

    fun problem(code: String): String = when (code) {
      "RESOURCE_BUSY", "CALL_IN_PROGRESS" -> "The phone cannot speak now: a call or another voice feature is using its audio."
      "POLICY_DISABLED", "POLICY_REVOKED", "CONSUMER_NOT_AUTHORIZED" -> "The user turned voice features off in Taku AI settings."
      "MODEL_MISSING" -> "The voice model is not installed on this phone."
      "ENGINE_LOST", "CONFIG_UNAVAILABLE" -> "The speech engine is not running."
      else -> "The phone could not read the last reply aloud."
    }
  }
}

/** A reply as it should be spoken: without markup, and short enough to sit through. */
internal data class SpeechText(val text: String, val language: String) {
  val estimateMs: Long = estimate(text)

  /**
   * What is left once [playedMs] were heard, or null when that was all. It starts over at the clause that was cut off.
   * Voices differ in speed, so the position is guessed early: better a few words twice than some not at all.
   */
  fun after(playedMs: Long): SpeechText? {
    if (playedMs <= 0) return this
    var heard = playedMs * 3 / 4
    val cut = text.indices.firstOrNull { heard -= cost(text[it]); heard < 0 } ?: return null
    val start = text.substring(0, cut).indexOfLast { it in ENDS || it in PAUSES } + 1
    return text.substring(start).trim().takeIf { it.any(Char::isLetterOrDigit) }?.let { SpeechText(it, language) }
  }

  companion object {
    const val CHINESE = "zh-CN"
    const val ENGLISH = "en-US"
    /** Nobody listens to a voice for longer. */
    const val MAX_MS = 40_000L
    private const val ENDS = "。！？!?；;.…"
    private const val PAUSES = "，,、：:"

    private val fence = Regex("(?s)```.*?(```|$)")
    private val link = Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)")
    private val url = Regex("<?(?<![A-Za-z0-9])(?:[a-zA-Z][a-zA-Z0-9+.-]*://|www\\.)[A-Za-z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%]+>?")
    private val lineStart = Regex("(?m)^[ \\t]*(?:#{1,6}[ \\t]+|>[ \\t]?|[-*+•][ \\t]+(?:\\[[ xX]\\][ \\t]+)?)+")
    private val rule = Regex("(?m)^[ \\t]*(?:[-*_=|:][ \\t]*){3,}$")
    private val emphasis = Regex("[*`~]+")
    private val markup = Regex("[_#|<>\\{\\}\\[\\]\\\\^]+")
    private val gap = Regex("\\s+(?=[$ENDS$PAUSES])|(?<=\\s)\\s+")
    private val arrow = Regex("\\s*(?:->|=>|[←-⇿➔➜➡])\\uFE0F?\\s*")
    private val keycap = Regex("([0-9#*])\\uFE0F?\\u20E3")
    private val date = Regex("(?<!\\d)(\\d{4})-(\\d{1,2})-(\\d{1,2})(?!\\d)")
    private val time = Regex("(?<![\\d:])([01]?\\d|2[0-3])[:：]([0-5]\\d)(?![\\d:：])")
    private val percent = Regex("(\\d+(?:\\.\\d+)?)\\s*[%％]")
    private val degrees = Regex("\\s*(?:°\\s*[Cc]?|℃)")
    private val yuan = Regex("[¥￥]\\s*(\\d+(?:,\\d{3})*(?:\\.\\d+)?)")
    private val dollars = Regex("\\$\\s*(\\d+(?:,\\d{3})*(?:\\.\\d+)?)")
    private val slash = Regex("(?<=\\D)\\s*/\\s*(?=\\D)")

    fun of(raw: String): SpeechText? {
      var text = raw.take(4_000)
        .replace(fence, " ")
        .replace(link, "$1")
        .replace(url, " ")
        .replace(rule, "")
        .replace(lineStart, "")
        .replace(keycap, "$1")
      val chinese = text.any(::han)
      text = text.replace(arrow, if (chinese) "，" else ", ")
      text = if (chinese) chineseSymbols(text) else text.replace(degrees, " degrees")
      text = speakable(text.replace(emphasis, "").replace(markup, " ")).lines()
        .map { it.replace(gap, "").trim() }.filter { line -> line.any(Char::isLetterOrDigit) }
        // A line is a sentence of its own even without punctuation.
        .joinToString("") { if (it.last() in ENDS || it.last() in PAUSES) "$it " else it + if (chinese) "。" else ". " }
        .trim()
      text = shorten(text)
      val letters = text.filter(Char::isLetter)
      if (text.none(Char::isLetterOrDigit) || letters.count(::readable) * 2 < letters.length) return null
      return SpeechText(text, if (text.any(::han)) CHINESE else ENGLISH)
    }

    /** Kokoro's Chinese front end reads these as letters or drops them. */
    private fun chineseSymbols(text: String) = text
      .replace(date, "$1年$2月$3日")
      .replace(time) { it.groupValues[1].trimStart('0').ifEmpty { "0" } + "点" + minutes(it.groupValues[2]) }
      .replace(percent, "百分之$1")
      .replace(degrees, "度")
      .replace(yuan) { it.groupValues[1].replace(",", "") + "元" }
      .replace(dollars) { it.groupValues[1].replace(",", "") + "美元" }
      .replace(slash, "、")

    private fun minutes(value: String) = when {
      value == "00" -> ""
      value[0] == '0' -> "零${value[1]}分"
      else -> "${value}分"
    }

    private fun speakable(text: String) = buildString {
      text.codePoints().forEach { c ->
        when (Character.getType(c).toByte()) {
          Character.OTHER_SYMBOL, Character.MODIFIER_SYMBOL, Character.PRIVATE_USE, Character.SURROGATE,
          Character.UNASSIGNED -> append(' ')
          Character.FORMAT, Character.ENCLOSING_MARK, Character.NON_SPACING_MARK -> Unit
          Character.CONTROL -> append(if (c == '\n'.code) '\n' else ' ')
          else -> appendCodePoint(c)
        }
      }
    }

    private fun shorten(text: String): String {
      var spent = 0L
      val limit = text.indices.firstOrNull { spent += cost(text[it]); spent > MAX_MS } ?: return text
      val kept = text.substring(0, limit)
      val end = kept.indexOfLast { it in ENDS }.takeIf { it >= limit / 3 }
        ?: kept.indexOfLast { it in PAUSES || it.isWhitespace() }.takeIf { it >= limit / 3 }
        ?: (limit - 1)
      return kept.substring(0, end + 1).trimEnd { it in PAUSES || it.isWhitespace() || it.isHighSurrogate() }
    }

    private fun estimate(text: String) = text.sumOf(::cost)

    /** Measured on Kokoro's zh voices at speed 1, rounded up. */
    private fun cost(c: Char): Long = when {
      han(c) || c.isDigit() -> 240L
      c.isWhitespace() -> 0L
      c in ENDS || c in PAUSES -> 300L
      else -> 80L
    }

    private fun han(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN
    private fun readable(c: Char) = han(c) || Character.UnicodeScript.of(c.code) == Character.UnicodeScript.LATIN
  }
}
