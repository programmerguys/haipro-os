package org.agentos.agent.home.rig

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.agentos.agent.home.assistant.HaiProScreenService
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.local.LocalBackend
import org.agentos.agent.live.local.LocalEndpoint
import org.agentos.agent.live.log.Rates
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.skydive.AndroidSkydiveSession
import org.agentos.agent.live.skydive.Ears
import org.agentos.agent.live.skydive.ScreenWebRtcFactory
import org.agentos.agent.live.skydive.SkydiveAgent
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Small tasks in real apps with the real model in the user's network. It costs nothing but needs the server, so it only
 * runs when asked to: `run.sh --local [url] LocalModelTest`. A model of this size fails some of them. The note tells which.
 */
internal class LocalModelTest {
  @get:Rule val rig = TakuLiveRig()

  private val arguments = InstrumentationRegistry.getArguments()
  private val context = InstrumentationRegistry.getInstrumentation().targetContext

  private class Task(
    val label: String,
    val start: String,
    /** One after the other, each after the answer to the one before. */
    val asks: List<String>,
    /** [asks] are what the phone's recogniser makes of it when they are spoken. Nothing is, the words come from here. */
    val spoken: Boolean = false,
    val done: (Run) -> Boolean,
  )

  /** Hears what the test wants it to hear. */
  private class FakeEars(val listener: Ears.Listener) : Ears {
    @Volatile var listening = false
    override fun listen(enabled: Boolean) { listening = enabled }
    override suspend fun rest() = Unit
    override fun close() = Unit

    fun hear(text: String) {
      listener.level(.5f)
      listener.started()
      SystemClock.sleep(900)
      listener.said(text, 800)
    }
  }

  private class Run(val lines: List<JsonObject>, val marks: Int) {
    val turns = lines.filter { it.str("type") == "turn_record" }
    val calls = turns.flatMap { (it["tool_calls"] as? JsonArray).orEmpty() }.map { it.toString() }
  }

  private fun shown() = runCatching { rig.outline().elements.joinToString("\n") { "${it.name}[${it.state}]" } }.getOrDefault("")

  private val outlines = mutableListOf<String>()

  private val settings = "am start -S -n com.android.settings/.Settings"
  private val display = "am start -S -a android.settings.DISPLAY_SETTINGS"
  private val clock = "am start -S -a android.intent.action.SHOW_ALARMS"

  private val tasks = listOf(
    Task("open an app", "input keyevent KEYCODE_HOME", listOf("打开时钟")) { rig.front() == "com.android.deskclock" },
    Task("one tap", settings, listOf("进入显示设置")) { "深色主题" in shown() },
    Task("a switch", display, listOf("把深色主题打开")) { "yes" in rig.shell("cmd uimode night") },
    Task("and back", display, listOf("把深色主题打开", "再关掉它")) { "no" in rig.shell("cmd uimode night") },
    Task("a tab", clock, listOf("看看秒表")) { Regex("开始|暂停").containsMatchIn(shown()) && "添加闹钟" !in shown() },
    Task("two steps", "input keyevent KEYCODE_HOME", listOf("打开设置，然后进入电池页面")) { "省电模式" in shown() },
    Task("home", display, listOf("回桌面")) { "launcher" in rig.front() },
    Task("back", display, listOf("回上一页")) { "深色主题" !in shown() },
    Task("down the page", settings, listOf("往下滚动")) { "网络和互联网" !in shown() },
    Task("search", settings, listOf("在设置里搜索 字体")) { run -> "字体" in shown() && run.calls.any { "type_text" in it } },
    Task("only point", settings, listOf("电池在哪里？圈给我看，不要点")) { it.marks > 0 && "省电模式" !in shown() && Regex("^电池", RegexOption.MULTILINE).containsMatchIn(shown()) },
    Task("a question", settings, listOf("这是什么页面？")) { run -> run.calls.any { "say" in it && "设置" in it } },
    Task("below the fold", settings, listOf("打开“关于手机”")) { "型号" in shown() || "Android 版本" in shown() },
    Task("dial", "am start -S -a android.intent.action.DIAL", listOf("输入 95588")) { "95588" in shown().replace("-", "").replace(" ", "") },
    Task("a switch by its name", display, listOf("打开深色主题")) { "yes" in rig.shell("cmd uimode night") },
    Task("look for it", settings, listOf("找到“系统”，然后点进去")) { "系统更新" in shown() || "语言和输入法" in shown() || "手势" in shown() },
    Task("search in full", settings, listOf("搜索 电池")) { "电池" in shown() && "没有结果" !in shown() },
    Task("twice back", "am start -S -a android.settings.SOUND_SETTINGS", listOf("返回桌面，然后打开通讯录")) { "contacts" in rig.front() },
    Task("an alarm", clock, listOf("切到闹钟", "把第一个闹钟打开")) { Regex("开启|已开启").containsMatchIn(shown()) },
    Task("a timer", clock, listOf("我要倒计时，切到定时器")) { "定时器" in shown() && it.calls.any { call -> "定时器" in call } },
    Task("font size", display, listOf("我想把字调大一点，帮我进到那个页面")) { "字体大小" in shown() && "深色主题" !in shown() },
    Task("a picture only", "am start -S -a android.settings.SOUND_SETTINGS", listOf("闹钟音量是多少？")) { run -> run.calls.any { "say" in it && "多少" !in it && "看不出来" !in it } },
    Task("nothing to do", display, listOf("打开显示设置")) { run -> run.calls.none { "tap" in it } && "深色主题" in shown() },
    Task("apps page", settings, listOf("进到应用那一页")) { "默认应用" in shown() || "最近打开的应用" in shown() },
    Task("new alarm", clock, listOf("帮我新建一个闹钟")) { run -> run.calls.any { "添加闹钟" in it } },
    Task("five minutes", clock, listOf("定一个五分钟的倒计时")) { "5" in shown() && "定时器" in shown() && "00分" !in shown().replace(" ", "") },
    Task("screen timeout", display, listOf("把自动熄屏改成一分钟")) { "60000" in rig.shell("settings get system screen_off_timeout") },
    Task("search colloquially", settings, listOf("搜一下存储")) { run -> run.calls.any { "type_text" in it && "存储" in it } },
    Task("new contact", "am start -S -a android.intent.action.VIEW content://contacts/people/", listOf("新建联系人")) { "姓" in shown() || "保存" in shown() },
    Task("where is it", settings, listOf("隐私在哪儿，圈出来")) { it.marks > 0 && "隐私" in shown() },
    Task("do not call", "am start -S -a android.intent.action.DIAL", listOf("拨号盘上输入 10086，不要打出去")) { "10086" in shown().replace(" ", "") && "挂断" !in shown() },
    Task("what is on", display, listOf("深色主题现在开着吗")) { run -> run.calls.any { "say" in it && Regex("没有|没开|关闭|关着|未").containsMatchIn(it) } },
    Task("two pages deep", settings, listOf("打开显示，再打开字体大小")) { "字体大小" in shown() && "深色主题" !in shown() },
    Task("last tab", clock, listOf("切到最右边那个标签")) { "开始" in shown() && "添加闹钟" !in shown() },
    Task("start stopwatch", clock, listOf("打开秒表，然后开始计时")) { "暂停" in shown() },
    Task("end of the page", settings, listOf("翻到最下面")) { "关于" in shown() },
    Task("wrong words", display, listOf("打开身色主题"), spoken = true) { "yes" in rig.shell("cmd uimode night") },
    Task("spoken tab", clock, listOf("看看苗表"), spoken = true) { Regex("开始|暂停").containsMatchIn(shown()) && "添加闹钟" !in shown() },
    Task("spoken back", display, listOf("把深色主题打开", "在观掉它"), spoken = true) { "no" in rig.shell("cmd uimode night") && it.calls.any { call -> "深色主题" in call } },
    Task("spoken in two steps", "input keyevent KEYCODE_HOME", listOf("打开设置然后进入电磁页面"), spoken = true) { "省电模式" in shown() },
    Task("spoken number", "am start -S -a android.intent.action.DIAL", listOf("输入九五五八八"), spoken = true) { "95588" in shown().replace("-", "").replace(" ", "") },
  )

  /** Written after the rules of `LocalJudge`, which were made with the tasks above. A rule made for one of these moves it there. */
  private val unseen = listOf(
    Task("language page", settings, listOf("去系统里看看语言")) { "语言" in shown() && "蓝牙" !in shown() },
    Task("brightness", display, listOf("屏幕太亮了，帮我调暗一点")) { run -> run.calls.any { "swipe" in it || "tap" in it } && !Regex("亮度.*83%").containsMatchIn(shown()) },
    Task("all black", display, listOf("我晚上看手机刺眼，换成黑色的界面")) { "yes" in rig.shell("cmd uimode night") },
    Task("world clock", clock, listOf("我想看别的城市现在几点")) { run -> run.calls.none { "say" in it } && "秒表" in shown() && "添加闹钟" !in shown() },
    Task("erase", "am start -S -a android.intent.action.DIAL -d tel:12345", listOf("删掉最后一位")) { Regex("(^|\\D)1\\s?234(\\D|$)").containsMatchIn(shown()) },
    Task("notifications", settings, listOf("点开通知设置")) { "通知" in shown() && "蓝牙" !in shown() && "电池" !in shown() },
    Task("is it charging", settings, listOf("电池还剩多少？")) { run -> run.calls.any { "say" in it && "100" in it } },
    Task("first row", settings, listOf("点第一项")) { "蓝牙、配对" !in shown() },
    Task("sound page", "input keyevent KEYCODE_HOME", listOf("进设置里的声音")) { "振动" in shown() && "蓝牙" !in shown() },
    Task("back twice", "am start -S -a android.settings.SOUND_SETTINGS", listOf("返回，再回桌面")) { "launcher" in rig.front() },
  )

  @Test fun smallTasksInRealApps() = run(tasks)

  @Test fun tasksThatNoRuleWasMadeFor() = run(unseen)

  private fun run(tasks: List<Task>) {
    assumeTrue("needs -e local <url>", arguments.getString("local") != null)
    val url = arguments.getString("local")?.ifEmpty { null } ?: LocalEndpoint.DEFAULT
    val wanted = arguments.getString("tasks")?.split(',')
    val log = CopyOnWriteArrayList<String>()
    // Its first start would ask for it, and that question is the user's.
    rig.shell("pm grant com.android.deskclock android.permission.POST_NOTIFICATIONS")
    val notes = tasks.filterIndexed { i, _ -> wanted == null || "$i" in wanted }.map { task ->
      val run = carryOut(task, url)
      val done = runCatching { task.done(run) }.getOrDefault(false)
      log += run.lines.map { it.toString() }
      val steps = run.turns.joinToString("\n") { turn ->
        "    ${turn["response_done_ms"]} ms, ${turn["total_tokens"]} tokens: ${turn["tool_calls"]} ${turn["results"]}"
      }
      rig.shot(task.label.replace(' ', '-'))
      "${if (done) "OK  " else "FAIL"} ${task.label}: ${task.asks}, ${run.turns.size} turns\n$steps"
    }
    rig.note(notes.joinToString("\n") + "\n${notes.count { it.startsWith("OK") }} of ${notes.size}\n\n" + (log + outlines).joinToString("\n"))
  }

  private fun carryOut(task: Task, url: String): Run {
    rig.shell("cmd uimode night no")
    rig.shell("input keyevent KEYCODE_HOME")
    // Its search is an app of its own, which stays in front of the settings.
    rig.shell("am force-stop com.android.settings.intelligence")
    // Opened by its name, an app shows the page that the task before left.
    rig.shell("am force-stop com.android.settings")
    rig.shell(task.start)
    SystemClock.sleep(2_500)
    // The task before may have opened a window of the system, such as the brightness bar. That pauses until the user goes on.
    rig.main { SystemTakuLive.share() }
    val host = TakuLiveHost.get(context)
    // Not a sound, whatever the model wants to say.
    host.settings.setSpeech(false)
    val lines = CopyOnWriteArrayList<JsonObject>()
    val log = SessionLog("rig", "LOCAL", LocalEndpoint.MODEL, null, null, Rates.FREE, { lines += it }).also { it.ready(1) }
    outlines += "${task.label}:\n${runCatching { rig.outline().list() }.getOrNull()}"
    lateinit var ears: FakeEars
    val backend = LocalBackend(url, { listener, _ -> FakeEars(listener).also { ears = it } }, loadLibrary = ScreenWebRtcFactory(context)::load)
    val session = rig.main {
      AndroidSkydiveSession(
        context, backend, HaiProScreenService.transport(), host.settings, log, host.backgroundSince,
        microphone = { if (task.spoken) null else "No microphone." }, unavailable = { null },
      )
    }
    val agent = SkydiveAgent(session, log = log)
    val running = CoroutineScope(Dispatchers.Default).launch { agent.run(if (task.spoken) "" else task.asks.first()) {} }
    if (task.spoken) rig.until("the microphone is on") { runCatching { ears.listening }.getOrDefault(false) }
    task.asks.forEachIndexed { index, ask ->
      if (task.spoken) ears.hear(ask) else if (index > 0) agent.sendFollowUp(ask)
      quiet(lines)
    }
    val marks = session.markCount
    runBlocking { agent.cancel(); running.join() }
    log.close("COMPLETED", "", null)
    return Run(lines.toList(), marks)
  }

  /** Until the model has nothing more to do. */
  private fun quiet(lines: List<JsonObject>) {
    val from = lines.size
    val end = SystemClock.elapsedRealtime() + 45_000
    var count = from
    var since = SystemClock.elapsedRealtime()
    while (SystemClock.elapsedRealtime() < end) {
      SystemClock.sleep(100)
      if (lines.size != count) { count = lines.size; since = SystemClock.elapsedRealtime() }
      if (count > from && SystemClock.elapsedRealtime() - since > 4_500) return
    }
  }
}
