package org.agentos.agent.home.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.live.skydive.Ears
import org.agentos.audio.AudioClient
import org.json.JSONObject

/**
 * Hears Taku Live's user with the Audio Engine's local recogniser. It is always that one, and never the online one that
 * the user may have chosen for dictation: this is the mode that costs nothing and sends no sound anywhere. The sound
 * itself stays in the Engine's process. Main thread only, except [rest] and [close].
 */
internal class TakuLiveEars(
  context: Context,
  private val listener: Ears.Listener,
  /** The phone's own voice is audible. */
  speaking: () -> Boolean,
) : Ears {
  private val app = context.applicationContext
  private val main = Handler(Looper.getMainLooper())
  private var client: AudioClient? = null
  private var openRequest = ""
  private var session = ""
  private var resting: CompletableDeferred<Unit>? = null

  private val flow: HearingFlow = HearingFlow(
    object : HearingFlow.Engine {
      override fun connect() = this@TakuLiveEars.connect()
      override fun disconnect() = release()
      override fun open() = send {
        session = ""
        openRequest = it.open(JSONObject().put("purpose", "DICTATION").put("language", "zh-CN").put("profileId", "zipformer"))
      }
      override fun cancel() = send { it.cancel(session) }
      override fun rested() { resting?.complete(Unit) }
      override fun wake(delayMs: Long?) {
        main.removeCallbacks(timer)
        if (delayMs != null) main.postDelayed(timer, delayMs)
      }
    },
    listener,
    speaking,
    SystemClock::elapsedRealtime,
  )
  private val timer = Runnable { flow.timeout() }

  override fun listen(enabled: Boolean) {
    if (!enabled || EngineVoiceInput.available(app)) flow.listen(enabled) else listener.failed(true)
  }

  override suspend fun rest() = withContext(Dispatchers.Main.immediate) {
    val done = CompletableDeferred<Unit>()
    resting = done
    flow.rest()
    // If it takes longer, the voice is refused and the reply is only seen.
    withTimeoutOrNull(REST_WITHIN_MS) { done.await() }
    resting = null
  }

  override fun close() { main.post { flow.close() } }

  private fun connect() {
    release()
    lateinit var next: AudioClient
    next = AudioClient(app, object : AudioClient.Listener {
      override fun connected() { if (client === next) flow.connected() }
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
    session = ""
    // The Engine cancels every session of a closed connection.
    runCatching { old.close() }
  }

  private fun send(request: (AudioClient) -> Unit) {
    val current = client ?: return
    runCatching { request(current) }.onFailure { main.post { if (client === current) flow.lost() } }
  }

  private fun handle(message: JSONObject) {
    if (message.optString("type") == "response") {
      val error = message.optJSONObject("error")?.optString("code").takeUnless { message.optBoolean("ok") }
      when {
        message.optString("id") != openRequest -> Unit
        // The code only: never what was said.
        error != null -> { Log.i("TakuLive", "ears: refused ($error)"); flow.failed(error) }
        else -> {
          session = message.getJSONObject("result").getString("sessionId")
          flow.opened()
        }
      }
      return
    }
    val data = message.optJSONObject("data") ?: return
    if (session.isEmpty() || data.optString("sessionId") != session) return
    when (data.optString("kind")) {
      "Running" -> flow.running()
      "Level" -> data.optDouble("level", Double.NaN).takeUnless(Double::isNaN)?.let { listener.level(it.toFloat()) }
      "Text" -> flow.heard(data.optString("text"), data.optBoolean("final"))
      "Closed" -> {
        session = ""
        flow.closed(data.optString("reason"))
      }
    }
  }

  private companion object {
    const val REST_WITHIN_MS = 1_500L
  }
}

/** The order of one listening connection and what makes up one request, without Android. */
internal class HearingFlow(
  private val engine: Engine,
  private val listener: Ears.Listener,
  private val speaking: () -> Boolean,
  private val now: () -> Long,
) {
  interface Engine {
    fun connect()
    fun disconnect()
    fun open()
    fun cancel()
    /** Nothing of ours is open any more. */
    fun rested()
    /** Call [timeout] after this long, replacing the previous request; null only clears it. */
    fun wake(delayMs: Long?)
  }

  private enum class Phase { OFF, CONNECTING, READY, OPENING, HEARING, CLOSING, DEAD }

  private var phase = Phase.OFF
  private var phaseUntil: Long? = null
  private var wanted = false
  private var opened = false

  /** [rest] was asked for and the phone has not finished speaking. */
  private var resting = false
  private var spoke = false
  private var restUntil = 0L

  /** After trouble: not before this. */
  private var retryAt: Long? = null
  private var troubledSince: Long? = null
  private var broken = false

  private var talking = false
  private var sentence = ""
  private var lastWordAt = 0L
  private var sentenceUntil: Long? = null

  fun listen(on: Boolean) {
    if (phase == Phase.DEAD || wanted == on) return
    wanted = on
    // Speech that began before the microphone was turned on.
    if (on && speaking()) rest()
    update()
  }

  fun rest() {
    if (phase == Phase.DEAD) return engine.rested()
    resting = true
    spoke = speaking()
    restUntil = now() + SPEAKS_WITHIN_MS
    update()
    if (phase != Phase.CLOSING) engine.rested()
  }

  fun connected() {
    if (phase != Phase.CONNECTING) return
    enter(Phase.READY)
    update()
  }

  fun opened() {
    opened = true
    if (phase == Phase.CLOSING) engine.cancel()
  }

  fun running() {
    if (phase != Phase.OPENING) return
    troubledSince = null
    enter(Phase.HEARING)
    mend()
  }

  /** The recogniser says [final] after half a second of silence. People also pause for that long between two words. */
  fun heard(text: String, final: Boolean) {
    if (phase != Phase.HEARING) return
    val words = text.count { it.isLetterOrDigit() && it !in FILLERS }
    // A noise often makes one syllable for a moment.
    if (!talking && words < (if (final) 1 else 2)) return
    if (!talking) {
      talking = true
      listener.started()
    }
    if (final) {
      if (words > 0) sentence = DictationTranscript.join(sentence, text.trim())
      lastWordAt = now() - ENDPOINT_MS
    }
    sentenceUntil = now() + if (final) PAUSE_MS else STALL_MS
    schedule()
  }

  fun closed(reason: String) {
    when (phase) {
      Phase.CLOSING -> {
        enter(Phase.READY)
        engine.rested()
        update()
      }
      Phase.OPENING, Phase.HEARING -> {
        enter(Phase.READY)
        trouble(reason)
      }
      else -> Unit
    }
  }

  /** The Engine refused to open. */
  fun failed(code: String) = closed(code)

  /** The Engine's process or connection is gone. */
  fun lost() {
    if (phase == Phase.DEAD) return
    engine.disconnect()
    enter(Phase.OFF)
    engine.rested()
    trouble("ENGINE_LOST")
  }

  fun close() {
    if (phase == Phase.DEAD) return
    phase = Phase.DEAD
    talking = false
    engine.wake(null)
    engine.disconnect()
    engine.rested()
  }

  fun timeout() {
    val now = now()
    if (sentenceUntil.due(now)) endSentence()
    if (resting) {
      if (speaking()) spoke = true else if (spoke || now >= restUntil) resting = false
    }
    if (retryAt.due(now)) {
      retryAt = null
      // The session turns the microphone off when it hears that it failed, and on again after this.
      mend()
    }
    if (phaseUntil.due(now)) return lost()
    update()
  }

  private fun Long?.due(now: Long) = this != null && now >= this

  private fun update() {
    val wanted = wanted && !resting
    when (phase) {
      Phase.OFF -> if (wanted && retryAt == null) {
        enter(Phase.CONNECTING, CONNECT_MS)
        engine.connect()
      }
      Phase.READY -> if (wanted && retryAt == null) {
        opened = false
        enter(Phase.OPENING, OPEN_MS)
        engine.open()
      }
      Phase.OPENING, Phase.HEARING -> if (!wanted) {
        endSentence()
        enter(Phase.CLOSING, CLOSE_MS)
        if (opened) engine.cancel()
      }
      else -> Unit
    }
    schedule()
  }

  /** What was heard is passed on, also when the rest of it never comes. */
  private fun endSentence() {
    sentenceUntil = null
    if (!talking) return
    talking = false
    val text = sentence
    sentence = ""
    if (text.isEmpty()) listener.dropped() else listener.said(text, now() - lastWordAt)
  }

  private fun trouble(code: String) {
    endSentence()
    val now = now()
    val since = troubledSince ?: now.also { troubledSince = it }
    if (code in PASSING && now - since < PATIENCE_MS) {
      retryAt = now + RETRY_MS
    } else {
      retryAt = now + REPAIR_MS
      broken = true
      listener.failed(true)
    }
    schedule()
  }

  private fun mend() {
    if (!broken) return
    broken = false
    listener.failed(false)
  }

  private fun enter(next: Phase, deadlineMs: Long? = null) {
    phase = next
    phaseUntil = deadlineMs?.let { now() + it }
    schedule()
  }

  private fun schedule() {
    if (phase == Phase.DEAD) return
    val now = now()
    val next = listOfNotNull(phaseUntil, sentenceUntil, retryAt, if (resting) now + LOOK_MS else null).minOrNull()
    engine.wake(next?.let { maxOf(0, it - now) })
  }

  companion object {
    /** The recogniser's own rule, see `StreamingRecognizer`. */
    const val ENDPOINT_MS = 450L
    /** The first words after a pause of 300 ms are known 300 ms after this rule ended the ones before. */
    const val PAUSE_MS = 350L
    /** The recogniser ends a sentence itself after 12 seconds. */
    const val STALL_MS = 15_000L
    const val CONNECT_MS = 10_000L
    const val OPEN_MS = 10_000L
    const val CLOSE_MS = 3_000L
    /** While the Engine lets go of its last voice. */
    const val RETRY_MS = 250L
    const val PATIENCE_MS = 5_000L
    const val REPAIR_MS = 10_000L
    /** A reply that has not become audible by then never will. */
    const val SPEAKS_WITHIN_MS = 8_000L
    const val LOOK_MS = 100L

    private val PASSING = setOf("RESOURCE_BUSY", "ENGINE_LOST", "CONFIG_UNAVAILABLE", "canceled", "completed")
    private const val FILLERS = "嗯啊呃哦喔噢哎诶唉额呀哈唔"
  }
}
