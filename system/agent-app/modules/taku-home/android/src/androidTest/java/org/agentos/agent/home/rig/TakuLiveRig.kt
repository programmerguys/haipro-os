package org.agentos.agent.home.rig

import android.app.UiAutomation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.agentos.agent.home.assistant.HaiProScreenService
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.control.CaptureRejected
import org.agentos.agent.live.control.ScreenCommandRequest
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.control.ScreenTransport
import org.agentos.agent.live.skydive.ScreenCommand
import org.agentos.agent.live.skydive.SkydiveCommands
import org.agentos.agent.live.skydive.SkydiveDisplay
import org.json.JSONTokener
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Runs the real [HaiProScreenService] against [RigActivity] in a session that exists only in this
 * process: no network, account, microphone or model. Operations are written as the service sends
 * them, so a test covers the translator, the validation and Android's handling of the result.
 */
internal class TakuLiveRig : TestWatcher() {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext
  // The default UiAutomation would disconnect every accessibility service, including ours.
  private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
  private lateinit var name: String
  private lateinit var screen: ScreenTransport
  private lateinit var commands: SkydiveCommands
  lateinit var activity: RigActivity private set
  lateinit var display: SkydiveDisplay private set

  override fun starting(description: Description) {
    name = description.methodName
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    enableService()
    activity = instrumentation.startActivitySync(
      Intent(context, RigActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
    ) as RigActivity
    main {
      val host = TakuLiveHost.get(context)
      SystemTakuLive.changed(true)
      host.backgroundSince.value = System.currentTimeMillis()
      screen = HaiProScreenService.transport()
      screen.watch { touches += SystemClock.uptimeMillis() - it }
    }
    display = frame()
    commands = SkydiveCommands(display, true)
  }

  override fun finished(description: Description) {
    main {
      if (::screen.isInitialized) screen.close()
      SystemTakuLive.changed(false)
      TakuLiveHost.current?.backgroundSince?.value = null
      if (::activity.isInitialized) activity.finish()
    }
    shell("input keyevent KEYCODE_HOME")
  }

  override fun failed(e: Throwable, description: Description) { shot("failed") }

  private fun enableService() {
    if (main { HaiProScreenService.available() }) return
    val service = ComponentName(context, HaiProScreenService::class.java).flattenToString()
    // Writing the same value again is not a change, so a service lost with the last process would stay lost.
    shell("settings delete secure enabled_accessibility_services")
    shell("settings put secure enabled_accessibility_services $service")
    shell("settings put secure accessibility_enabled 1")
    until("the screen service to connect", 10_000) { HaiProScreenService.available() }
  }

  // Session

  /** A screenshot delivered to the model. Every command needs one that is at most two seconds old. */
  fun frame(): SkydiveDisplay = runBlocking {
    val end = SystemClock.elapsedRealtime() + 5_000
    while (true) {
      try {
        val frame = screen.capture()
        screen.submitted()
        return@runBlocking frame.use { it.display }
      } catch (e: CaptureRejected) {
        if (SystemClock.elapsedRealtime() > end) throw AssertionError("No frame for 5 s, front is ${main { HaiProScreenService.front() }}", e)
        delay(100)
      }
    }
    @Suppress("UNREACHABLE_CODE") error("unreachable")
  }

  /** One request to the service, after a fresh frame. */
  fun send(request: ScreenCommandRequest) {
    if (!batching) frame()
    runBlocking { screen.command(request) }
  }

  /** Several commands decided on one frame, as when the model sends tap and text together. */
  fun together(block: TakuLiveRig.() -> Unit) {
    frame()
    batching = true
    try { block() } finally { batching = false }
  }
  private var batching = false

  /** One command as the model sends it, in image pixels. */
  fun wire(type: String, body: JsonObjectBuilder.() -> Unit = {}) {
    val command = buildJsonObject { put("type", "computer.$type"); body() }
    when (val action = commands.parse(Json.parseToJsonElement(command.toString()).jsonObject)) {
      is ScreenCommand.Input -> send(action.command)
      ScreenCommand.Move -> Unit
      else -> error("The rig does not carry out $action")
    }
  }

  // What the session notices by itself

  /** How long after each touch by a finger the session heard of it, in milliseconds. */
  val touches = CopyOnWriteArrayList<Long>()
  val fence get() = screen.fence

  fun outline(): ScreenOutline = runBlocking { checkNotNull(screen.outline()) { "The app did not describe itself" } }

  /** A picture with its number, as the session takes it. */
  fun picture(): Long = runBlocking {
    val taken = System.currentTimeMillis()
    screen.capture(described = true).use { frame ->
      screen.submitted()
      val (cells, columns) = frame.cells()
      fence.pictured(taken, frame.begun, cells, columns, frame.display.width.toDouble() / frame.display.screenWidth)
    }
  }

  fun late(seen: Long, at: ScreenPoint) = fence.late(seen, at, display.width.toDouble() / display.screenWidth)

  /**
   * A finger on a touch screen that exists only for this: Android's kernel makes the events, so they arrive like those of
   * a real finger. [to]: where it slides.
   */
  fun finger(at: ScreenPoint, holdMs: Int = 80, to: ScreenPoint? = null) {
    val steps = 10
    val script = buildList {
      add(FINGER.format(display.screenWidth - 1, display.screenHeight - 1))
      add("""{"id":1,"command":"delay","duration":1200}""")
      fun events(vararg parts: Any) = add("""{"id":1,"command":"inject","events":[${(parts.toList() + listOf("EV_SYN", "SYN_REPORT", 0)).joinToString { if (it is String) '"' + it + '"' else it.toString() }}]}""")
      events("EV_ABS", "ABS_MT_SLOT", 0, "EV_ABS", "ABS_MT_TRACKING_ID", 1, "EV_ABS", "ABS_MT_POSITION_X", at.x, "EV_ABS", "ABS_MT_POSITION_Y", at.y, "EV_KEY", "BTN_TOUCH", 1)
      for (i in 1..steps) {
        add("""{"id":1,"command":"delay","duration":${maxOf(holdMs / steps, 8)}}""")
        if (to != null) events("EV_ABS", "ABS_MT_POSITION_X", at.x + (to.x - at.x) * i / steps, "EV_ABS", "ABS_MT_POSITION_Y", at.y + (to.y - at.y) * i / steps)
      }
      events("EV_ABS", "ABS_MT_TRACKING_ID", -1, "EV_KEY", "BTN_TOUCH", 0)
      add("""{"id":1,"command":"delay","duration":300}""")
    }.joinToString("\n")
    val (output, input) = automation.executeShellCommandRw("uinput -")
    ParcelFileDescriptor.AutoCloseOutputStream(input).use { it.write(script.toByteArray()) }
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
  }

  val sharing get() = main { SystemTakuLive.permit() != null }

  // Touch and navigation. Points are screen pixels.

  fun tap(at: ScreenPoint, count: Int = 1) = wire("click") { point(at); put("count", count) }
  fun longPress(at: ScreenPoint) = wire("click") { point(at); put("button", "right") }
  fun drag(from: ScreenPoint, to: ScreenPoint) = wire("drag") {
    put("from", buildJsonObject { point(from) })
    put("to", buildJsonObject { point(to) })
  }
  /** A negative [share] of the screen height moves down the page, like a mouse wheel. */
  fun scroll(at: ScreenPoint, share: Double) {
    wire("move") { point(at) }
    wire("scroll") { put("dy", display.height * share) }
  }
  /** [direction] is in or out, [size] is small, medium or large. */
  fun zoom(direction: String, at: ScreenPoint, size: String) {
    val (x, y) = image(at)
    wire("text") { put("text", "@taku zoom $direction $x,$y $size") }
  }
  fun back() = wire("hotkey") { put("name", "escape") }
  fun home() = wire("hotkey") { put("name", "show_desktop") }
  /** Null when Android took the launch, as in [TakuLiveApps.open]. */
  fun open(app: String): String? = main { TakuLiveApps.open(service(), app) }

  /** Names are read in the background once per process. A session starts that early, a test may not. */
  fun untilAppsAreKnown() = until("the app list") { "loading" !in TakuLiveApps.open(service(), "no such app").orEmpty() }

  /** Main thread. The service, as the session itself may reach it. */
  fun service() =
    checkNotNull(screen.overlayHost()) { "The session stopped sharing, front is ${HaiProScreenService.front()}" }

  // Keyboard. The target field needs the focus first: tap(center(activity.line)).

  fun type(text: String) = wire("text") { put("text", text) }
  /** enter, backspace, forward_delete, tab, up, down, left, right, space... */
  fun press(key: String) = wire("press") { put("key", key) }
  fun hotkey(vararg keys: String) = wire("hotkey") { put("keys", buildJsonArray { keys.forEach { add(it) } }) }
  fun selectAll() = hotkey("cmd", "a")
  fun copy() = hotkey("cmd", "c")
  fun cut() = hotkey("cmd", "x")
  fun paste() = hotkey("cmd", "v")
  fun undo() = hotkey("cmd", "z")

  /** Android only answers the app that has the focus, which is [RigActivity] while a test edits. */
  var clipboard: String?
    get() = main { clips().primaryClip?.getItemAt(0)?.text?.toString() }
    set(value) = main { if (value == null) clips().clearPrimaryClip() else clips().setPrimaryClip(ClipData.newPlainText("rig", value)) }
  private fun clips() = activity.getSystemService(ClipboardManager::class.java)

  // Reading the result

  fun show(page: RigActivity.Page) {
    main { activity.show(page) }
    instrumentation.waitForIdleSync()
    if (page == RigActivity.Page.WEB) until("the web page") { activity.web.progress == 100 && activity.web.contentHeight > 0 }
  }

  fun center(view: View): ScreenPoint = main {
    val at = IntArray(2).also(view::getLocationOnScreen)
    ScreenPoint(at[0] + view.width / 2, at[1] + view.height / 2)
  }

  /** The value of a JavaScript expression in the WebView page, as text. */
  fun web(script: String): String {
    val answer = CompletableFuture<String>()
    main { activity.web.evaluateJavascript(script) { answer.complete(it) } }
    return JSONTokener(answer.get(5, TimeUnit.SECONDS)).nextValue().toString()
  }
  fun webCenter(id: String): ScreenPoint {
    val (x, y) = web("(r => (r.x + r.width / 2) + ' ' + (r.y + r.height / 2))(document.getElementById('$id').getBoundingClientRect())")
      .split(' ').map(String::toFloat)
    return main {
      val at = IntArray(2).also(activity.web::getLocationOnScreen)
      val density = activity.resources.displayMetrics.density
      ScreenPoint((at[0] + x * density).toInt(), (at[1] + y * density).toInt())
    }
  }

  /** The app in front according to Android, which does not depend on the service under test. */
  fun front(): String = Regex("topResumedActivity=ActivityRecord\\{\\S+ u\\d+ ([^/\\s]+)")
    .find(shell("dumpsys activity activities"))?.groupValues?.get(1).orEmpty()

  fun until(what: String, millis: Long = 5_000, done: () -> Boolean) {
    val end = SystemClock.elapsedRealtime() + millis
    while (!main(done)) {
      if (SystemClock.elapsedRealtime() > end) throw AssertionError("Waited $millis ms for $what")
      SystemClock.sleep(50)
    }
  }

  fun untilFront(app: String) {
    val end = SystemClock.elapsedRealtime() + 8_000
    while (front() != app) {
      if (SystemClock.elapsedRealtime() > end) throw AssertionError("Expected $app in front, but it is ${front()}")
      SystemClock.sleep(100)
    }
  }

  fun <T> main(block: () -> T): T {
    var result: Result<T>? = null
    instrumentation.runOnMainSync { result = runCatching(block) }
    return checkNotNull(result).getOrThrow()
  }

  fun shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

  /** Saved for run.sh to collect. Another app may need longer than [settle] to draw its first screen. */
  fun shot(label: String, settle: Long = 400) {
    SystemClock.sleep(settle)
    val image = automation.takeScreenshot() ?: return
    evidence("$name-$label.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** Measurements worth keeping when a test passes, collected with the screenshots. */
  fun note(text: String) = evidence("$name.txt").writeText(text)

  private fun evidence(file: String) = File(checkNotNull(context.getExternalFilesDir("rig")), file)

  private fun image(point: ScreenPoint) = point.x * display.width / display.screenWidth to point.y * display.height / display.screenHeight

  private fun JsonObjectBuilder.point(point: ScreenPoint) {
    val (x, y) = image(point)
    put("x", JsonPrimitive(x))
    put("y", JsonPrimitive(y))
  }

  private companion object {
    const val FINGER = """{"id":1,"command":"register","name":"Taku Test Finger","vid":6353,"pid":31249,"bus":"usb","port":"usb:taku",""" +
      """"configuration":[{"type":"UI_SET_EVBIT","data":["EV_KEY","EV_ABS"]},{"type":"UI_SET_KEYBIT","data":["BTN_TOUCH"]},""" +
      """{"type":"UI_SET_ABSBIT","data":["ABS_MT_SLOT","ABS_MT_TRACKING_ID","ABS_MT_POSITION_X","ABS_MT_POSITION_Y"]},{"type":"UI_SET_PROPBIT","data":["INPUT_PROP_DIRECT"]}],""" +
      """"abs_info":[{"code":"ABS_MT_SLOT","info":{"value":0,"minimum":0,"maximum":9,"fuzz":0,"flat":0,"resolution":0}},""" +
      """{"code":"ABS_MT_TRACKING_ID","info":{"value":0,"minimum":0,"maximum":65535,"fuzz":0,"flat":0,"resolution":0}},""" +
      """{"code":"ABS_MT_POSITION_X","info":{"value":0,"minimum":0,"maximum":%d,"fuzz":0,"flat":0,"resolution":0}},""" +
      """{"code":"ABS_MT_POSITION_Y","info":{"value":0,"minimum":0,"maximum":%d,"fuzz":0,"flat":0,"resolution":0}}]}"""
  }
}
