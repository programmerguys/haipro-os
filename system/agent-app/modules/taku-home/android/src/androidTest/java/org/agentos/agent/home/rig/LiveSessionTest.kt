package org.agentos.agent.home.rig

import android.app.AlertDialog
import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.agentos.agent.home.assistant.HaiProScreenService
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.skydive.AndroidSkydiveSession
import org.agentos.agent.live.skydive.MicrophoneLevel
import org.agentos.agent.live.skydive.ModelBackend
import org.agentos.agent.live.skydive.ModelLink
import org.agentos.agent.live.skydive.ScreenWebRtcFactory
import org.agentos.agent.live.skydive.SkydiveAbilities
import org.agentos.agent.live.skydive.SkydiveAgent
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.agentos.agent.live.skydive.SkydiveMediaStats
import org.agentos.agent.live.skydive.SpeechGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.webrtc.VideoFrame
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The real session, agent and screen service, with a model whose answers the test writes. So an answer can arrive at the
 * worst moment, again and again.
 */
internal class LiveSessionTest {
  @get:Rule val rig = TakuLiveRig()

  private class Seen(val takenAt: Long, val number: Long, val outline: ScreenOutline?)

  private class Script(private val load: () -> Unit) : ModelBackend {
    override val level = MicrophoneLevel()
    override val gate = SpeechGate()
    override val microphoneFailed = false
    override val showsPointer get() = false

    val pictures = CopyOnWriteArrayList<Seen>()
    val results = ConcurrentHashMap<String, String>()
    val notes = CopyOnWriteArrayList<String>()
    val turns = CopyOnWriteArrayList<SkydiveDisplay>()
    /** When the model was told to stop, since boot. */
    val stops = CopyOnWriteArrayList<Long>()
    val events = Channel<String>(Channel.UNLIMITED)

    override fun link(listening: Boolean, log: SessionLog): ModelLink {
      load()
      return object : ModelLink {
        override val events get() = this@Script.events
        override val connected = true
        override val mediaStats: SkydiveMediaStats? = null
        private var number = 0L
        private var outline: ScreenOutline? = null
        override suspend fun connect(goal: String, display: SkydiveDisplay, abilities: SkydiveAbilities) = Unit
        override fun listen(enabled: Boolean) = Unit
        override val wantsOutline = true
        override fun scene(number: Long, outline: ScreenOutline?) { this.number = number; this.outline = outline }
        override fun frame(frame: VideoFrame, image: Bitmap, takenAt: Long, closeUp: Boolean) { pictures += Seen(takenAt, number, outline) }
        override fun turned(display: SkydiveDisplay): String? { turns += display; return null }
        override fun takenOver(): Boolean { stops += SystemClock.uptimeMillis(); return true }
        override fun note(text: String): Boolean { notes += text; return true }
        override fun send(event: String): Boolean {
          val message = Json.parseToJsonElement(event).jsonObject
          for (result in message["results"]?.jsonArray.orEmpty()) results[result.jsonObject.text("command_id")] = result.jsonObject.text("status")
          return true
        }
        override fun sampleMedia() = Unit
        override fun close() { events.close() }
      }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
  }

  private lateinit var model: Script
  private lateinit var agent: SkydiveAgent
  private lateinit var running: Job
  @Volatile private var ended: Any? = null
  private var ids = 0
  private val record = CopyOnWriteArrayList<String>()

  @Before fun start() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val host = TakuLiveHost.get(context)
    model = Script(ScreenWebRtcFactory(context)::load)
    val log = SessionLog("rig", "SCRIPT", "none", null, null, null, { record += it.toString() })
    val session = rig.main {
      AndroidSkydiveSession(context, model, HaiProScreenService.transport(), host.settings, log, host.backgroundSince, unavailable = { null })
    }
    agent = SkydiveAgent(session, log = log)
    running = CoroutineScope(Dispatchers.Default).launch { ended = agent.run("go") {} }
    next()
  }

  @After fun stop() = runBlocking { agent.cancel(); running.join() }

  /** The first picture that is taken from now on. */
  private fun next(): Seen {
    val from = System.currentTimeMillis()
    try {
      rig.until("a picture", 8_000) { model.pictures.lastOrNull()?.let { it.takenAt >= from } == true }
    } catch (e: AssertionError) {
      throw AssertionError("${e.message}, the session has ended: $ended, ${model.pictures.size} pictures\n${record.takeLast(12).joinToString("\n")}", e)
    }
    // The session still has to note that it was sent. No model answers faster.
    Thread.sleep(50)
    return model.pictures.last()
  }

  private fun commands(on: Seen, vararg commands: String): List<String> {
    val sent = commands.map { "c${ids++}" to it }
    model.events.trySend(
      """{"type":"computer.commands","updates":[${sent.joinToString { (id, command) ->
        """{"op":"ready","command_id":"$id","input_video_capture_ntp_ms":${on.takenAt + 2_208_988_800_000},"command":$command}"""
      }}]}""",
    )
    return sent.map { it.first }
  }

  private fun image(at: ScreenPoint) = """"x":${at.x * rig.display.width / rig.display.screenWidth},"y":${at.y * rig.display.height / rig.display.screenHeight}"""

  private fun tap(on: Seen, at: ScreenPoint): String {
    val id = commands(on, """{"type":"computer.click",${image(at)}}""").single()
    rig.until("the result") { model.results.containsKey(id) }
    return model.results.getValue(id)
  }

  @Test fun noTapReachesADialogThatTheModelHasNotSeen() {
    val ok = run {
      val dialog = dialog {}
      Thread.sleep(800)
      rig.center(dialog.getButton(AlertDialog.BUTTON_POSITIVE)).also { rig.main { dialog.dismiss() } }
    }
    var hits = 0
    val lines = (0 until 40).map { round ->
      val seen = next()
      val before = hits
      val dialog = dialog { hits++ }
      Thread.sleep(round * 10L)
      val status = tap(seen, ok)
      Thread.sleep(250)
      rig.main { dialog.dismiss() }
      Thread.sleep(400)
      "opened ${round * 10} ms before the tap: $status, reached the dialog ${hits - before} times"
    }
    rig.note(lines.joinToString("\n") + "\n" + model.notes.joinToString("\n"))
    assertEquals(0, hits)
  }

  private fun dialog(confirmed: () -> Unit): AlertDialog = rig.main {
    AlertDialog.Builder(rig.activity).setTitle("Delete everything?").setMessage("This cannot be undone.").setPositiveButton("Delete") { _, _ -> confirmed() }.show()
  }

  @Test fun noTapReachesARowThatMovedUnderTheFinger() {
    rig.main { rig.activity.show(RigActivity.Page.LIST) }
    Thread.sleep(1_000)
    var moved = 0
    val lines = (0 until 24).map { round ->
      val seen = next()
      val row = checkNotNull(seen.outline) { "no outline on ${seen.takenAt}, the session has ended: $ended, outlines: ${model.pictures.map { it.outline?.elements?.size }}" }.elements.filter { it.name.startsWith("Row ") }[4 + round % 5]
      val at = row.point
      val wanted = row.name
      rig.activity.rows.clear()
      rig.main { rig.activity.list.smoothScrollBy(if (round % 2 == 0) 730 else -400, 150) }
      Thread.sleep(round * 15L)
      val status = tap(seen, at)
      Thread.sleep(300)
      val hit = rig.main { rig.activity.rows.toList() }
      val now = rig.main { (rig.activity.list.getChildAt(rig.activity.list.pointToPosition(400, at.y - rig.activity.list.let { l -> IntArray(2).also(l::getLocationOnScreen)[1] }) - rig.activity.list.firstVisiblePosition) as? TextView)?.text }
      if (now != wanted) moved++
      "after ${round * 15} ms: wanted $wanted, there is $now now, $status, hit $hit"
    }
    rig.note(lines.joinToString("\n") + "\n" + model.notes.joinToString("\n"))
    for (line in lines) {
      val wanted = line.substringAfter("wanted Row ").substringBefore(" ").trimEnd(',')
      assertTrue(line, line.endsWith("hit []") || line.endsWith("hit [$wanted]"))
    }
  }

  @Test fun aPageThatWasReplacedInTheSameWindowIsNotTapped() {
    rig.main { rig.activity.show(RigActivity.Page.LIST) }
    Thread.sleep(1_000)
    val refused = (0 until 6).count {
      rig.main { rig.activity.show(RigActivity.Page.LIST) }
      Thread.sleep(600)
      val seen = next()
      rig.main { rig.activity.show(RigActivity.Page.TOUCH) }
      Thread.sleep(it * 40L)
      tap(seen, ScreenPoint(400, 700)) == "failed"
    }
    rig.note("$refused of 6 refused\n${model.notes.joinToString("\n")}")
    assertEquals(6, refused)
    assertEquals(0, rig.main { rig.activity.touch.gestures.size })
  }

  @Test fun tapsOnAnUpToDatePictureAreNeverRefused() {
    rig.main { rig.activity.show(RigActivity.Page.LIST) }
    Thread.sleep(1_000)
    val results = (0 until 15).map { row -> next().let { seen -> tap(seen, checkNotNull(seen.outline) { "no outline on ${seen.takenAt}, the session has ended: $ended, outlines: ${model.pictures.map { it.outline?.elements?.size }}" }.elements.first { it.name == "Row $row" }.point) } }
    assertEquals(record.filter { "failed" in it || "false" in it }.toString(), List(15) { "succeeded" }, results)
    Thread.sleep(200)
    assertEquals((0 until 15).toList(), rig.main { rig.activity.rows.toList() })
  }

  /** Lying down and upright again, as for a remote desktop. */
  @Test fun theSessionOutlivesATurnedPhone() {
    fun turn(to: Int) = rig.shell("settings put system user_rotation $to")
    rig.shell("settings put system accelerometer_rotation 0")
    try {
      for (round in 0 until 6) {
        val lying = round % 2 == 0
        turn(if (lying) 1 else 0)
        rig.until("pictures of the turned screen, the session: $ended", 8_000) { model.turns.size > round }
        val now = model.turns.last()
        assertEquals("$now", lying, now.screenWidth > now.screenHeight)
        val seen = next()
        rig.main { rig.activity.touch.gestures.clear() }
        val at = ScreenPoint(now.screenWidth / 2, now.screenHeight / 2)
        val id = commands(seen, """{"type":"computer.click","x":${at.x * now.width / now.screenWidth},"y":${at.y * now.height / now.screenHeight}}""").single()
        rig.until("the result") { model.results.containsKey(id) }
        assertEquals("$round $record", "succeeded", model.results.getValue(id))
      }
      assertTrue("$ended", running.isActive)
      rig.note(model.turns.joinToString("\n"))
    } finally {
      turn(0)
    }
  }

  /** The finger arrives in the middle of a long batch. */
  @Test fun theUsersFingerEndsWhatIsStillToCome() {
    val delays = (0 until 5).map {
      val before = rig.main { rig.activity.touch.gestures.size }
      val finger = thread { rig.finger(ScreenPoint(900, 2_000), 120) }
      Thread.sleep(700)
      val stopped = model.stops.size
      val drag = """{"type":"computer.drag","from":{${image(ScreenPoint(300, 500))}},"to":{${image(ScreenPoint(300, 900))}}}"""
      val type = """{"type":"computer.press","key":"left"}"""
      val ids = commands(next(), drag, *Array(60) { type })
      finger.join()
      rig.until("the batch to end", 15_000) { model.results.containsKey(ids.last()) }
      val statuses = ids.map(model.results::getValue)
      val down = rig.main { rig.activity.touch.gestures.last { g -> g.downX > 800 }.downAt }
      val told = model.stops[stopped] - down
      assertTrue("something was left to stop: $statuses", statuses.last() == "failed")
      assertEquals("nothing after the first refusal", statuses.indexOf("failed"), statuses.count { s -> s == "succeeded" })
      assertTrue(rig.main { rig.activity.touch.gestures.size } > before)
      Thread.sleep(1_700)
      "model stopped $told ms after the finger came down, ${statuses.count { s -> s == "succeeded" }} of ${ids.size} commands had been carried out"
    }
    rig.note(delays.joinToString("\n"))
    // And the session goes on.
    assertEquals("succeeded", tap(next(), ScreenPoint(500, 1_200)))
  }

  /** The user ends the session while its finger is on the screen. */
  @Test fun aTapThatIsUnderWayIsTakenBackWhenTheSessionEnds() {
    commands(next(), """{"type":"computer.click",${image(ScreenPoint(500, 1_200))}}""")
    rig.until("the finger") { rig.activity.touch.held }
    val began = SystemClock.uptimeMillis()
    rig.main { SystemTakuLive.revokeScreen() }
    agent.cancel()
    rig.until("the finger to go") { !rig.activity.touch.held }
    rig.note("gone ${SystemClock.uptimeMillis() - began} ms after the session was ended")
    Thread.sleep(1_000)
    assertEquals(listOf(0, 0, 0, 1), rig.main { rig.activity.touch.run { listOf(gestures.size, taps, longPresses, cancelled.size) } })
  }

  /** The user's finger comes down while ours is on the screen. Theirs goes on, ours is gone. */
  @Test fun theUsersFingerIsNeverCutOff() {
    val met = (0 until 5).count {
      val before = rig.main { rig.activity.touch.cancelled.size }
      val finger = thread { rig.finger(ScreenPoint(900, 1_900), 300, ScreenPoint(900, 1_300)) }
      while (finger.isAlive) {
        // At most one touch for each picture. This one rests for a second.
        commands(next(), """{"type":"computer.click","button":"right",${image(ScreenPoint(300, 900))}}""")
        Thread.sleep(200)
      }
      rig.until("the user's whole gesture") { rig.activity.touch.gestures.any { g -> g.downX > 800 } }
      val swipe = rig.main { rig.activity.touch.gestures.last { g -> g.downX > 800 } }
      assertTrue("$swipe", swipe.upY < 1_350 && swipe.millis >= 250)
      rig.main { rig.activity.touch.gestures.clear() }
      Thread.sleep(1_700)
      rig.main { rig.activity.touch.cancelled.size } > before
    }
    rig.note("$met of 5 times the user's finger met ours")
    assertTrue("the fingers never met", met > 0)
    assertEquals(emptyList<Float>(), rig.main { rig.activity.touch.cancelled.filter { it > 800 } })
  }
}
