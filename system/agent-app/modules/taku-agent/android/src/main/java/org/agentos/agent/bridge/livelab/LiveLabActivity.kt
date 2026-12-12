package org.agentos.agent.bridge.livelab

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime
import org.agentos.agent.bridge.livehosts.LiveSlots
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import org.agentos.agent.bridge.livehosts.lock.LiveLockCanvas
import org.agentos.agent.bridge.livehosts.sysapps.LiveSysApps
import org.agentos.agent.bridge.liveshell.data.LiveData
import org.agentos.agent.bridge.liveshell.overlay.LiveControlCenterLauncher
import org.agentos.agent.bridge.livemorph.LiveMorphIsland
import org.json.JSONObject

/**
 * Live Lab (活体测试台): a launcher icon on the phone that tests the Living OS by hand, with no computer and no adb.
 *
 * 1. **SystemUI's camera-cutout island** ([LiveLabIsland]): posts a real `taku.island.v2` activity (task in progress
 *    or a flight countdown), updates it, flips it to an alert or done state, expands / collapses its card through
 *    SystemUI's island provider, clears it, and shows what SystemUI decided (`canShowIsland`, `state`).
 * 2. **Live hosts**: the control center ([LiveControlCenterLauncher]), the lock canvas ([LiveLockCanvas]) and the four
 *    system tools (`liveapp://clock|calc|files|settings`, [LiveSysApps]). Each goes through its own
 *    [LiveSurfaceGate], so with the master switch off it stays native, as on any phone; section 4 shows the switch.
 * 3. **Live data bus** ([LiveData]): every topic of the merged view (broker `bus.json` + the app's `local.json`) as
 *    it changes; pushes and clears Live Lab's own `livelab.*` topics (the broker's topics belong to `livedata/…`).
 * 4. **Switches and slots**: `files/live_home_surface`, `files/minus_one_surface`, each [LiveSlots] state and the hot
 *    bundle (liveui) slot; turns the master switch on or off, and the golden fallback of every slot (back to the
 *    native shell until the switch is touched again).
 * 5. **Proactive & live subpages** ([LiveLabMorph]): one tap plays a whole Proactive scene (the NH968 departure, a
 *    25-minute focus session): the scene's live data, `livemorph/trigger` on the broker (or, where the broker refuses an
 *    app caller, the same scene on the phone alone) and SystemUI's island ([LiveMorphIsland]); one tap ends it.
 *
 * Plain Views on purpose: no React, so the bench keeps working when the live shell it tests is broken.
 * The island's card buttons come back here ([onNewIntent]); they only move Live Lab's own test activity.
 */
class LiveLabActivity : Activity() {
  private val main = Handler(Looper.getMainLooper())
  private val io = Executors.newSingleThreadExecutor()
  private lateinit var island: LiveLabIsland
  private var state: LiveLabIslandPayloads.State? = null
  private val logLines = ArrayDeque<String>()

  private val capabilityObserver = object : android.database.ContentObserver(main) {
    override fun onChange(selfChange: Boolean) = reloadCapabilities()
  }
  private val screenshots by lazy { LiveScreenshotLab(this) }
  private lateinit var capabilityStatus: TextView
  private lateinit var islandStatus: TextView
  private lateinit var busStatus: TextView
  private lateinit var switchStatus: TextView
  private lateinit var morphStatus: TextView
  /** How the last Proactive demo ran: through the broker, or on the phone alone (and why). */
  private var morphPath = "还没有触发过"
  private lateinit var logView: TextView

  private val busListener: (String) -> Unit = { main.post { if (!isFinishing) { renderBus(); renderMorph() } } }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    island = LiveLabIsland(this)
    window.statusBarColor = BG
    window.navigationBarColor = BG
    setContentView(build())
    askForNotifications()
    log("Live Lab ready · ${packageName}")
    handleIslandAction(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleIslandAction(intent)
  }

  override fun onResume() {
    super.onResume()
    runCatching {
      contentResolver.registerContentObserver(Uri.parse("content://org.agentos.assistant.agent-gateway/livecap"), false, capabilityObserver)
    }
    LiveData.get(this).listen(busListener)
    refreshAll()
  }

  override fun onPause() {
    runCatching { contentResolver.unregisterContentObserver(capabilityObserver) }
    LiveData.existing()?.unlisten(busListener)
    super.onPause()
  }

  override fun onDestroy() {
    io.shutdownNow()
    super.onDestroy()
  }

  // ---- ① SystemUI island -----------------------------------------------------------------------------------------

  private fun pop(scene: LiveLabIslandPayloads.Scene) {
    val next = LiveLabIslandPayloads.initial(scene, System.currentTimeMillis())
    publish(next, alert = true, expand = true, what = if (scene == LiveLabIslandPayloads.Scene.FLIGHT) "弹出 · 航班倒计时" else "弹出 · 任务进行中")
  }

  private fun update() {
    val current = state ?: return log("更新：还没有弹出的灵动岛，先点「弹出」")
    val next = current.advanced()
    val detail = if (next.scene == LiveLabIslandPayloads.Scene.FLIGHT) "登机口 → ${next.gate}" else "进度 → ${(next.progress * 100).toInt()}%"
    publish(next, alert = false, expand = false, what = "更新 · $detail")
  }

  private fun toAlert() {
    val base = state ?: LiveLabIslandPayloads.initial(LiveLabIslandPayloads.Scene.TASK, System.currentTimeMillis())
    publish(base.copy(scene = LiveLabIslandPayloads.Scene.ALERT), alert = true, expand = true, what = "切换 · 提醒态")
  }

  private fun toDone() {
    val base = state ?: LiveLabIslandPayloads.initial(LiveLabIslandPayloads.Scene.TASK, System.currentTimeMillis())
    publish(base.copy(scene = LiveLabIslandPayloads.Scene.DONE, progress = 1.0), alert = true, expand = true, what = "切换 · 完成态")
  }

  private fun publish(next: LiveLabIslandPayloads.State, alert: Boolean, expand: Boolean, what: String) {
    val refused = island.post(next, alert)
    if (refused != null) {
      log("✗ $what：$refused" + if (refused == "notifications_disabled") "（在系统设置里允许 Taku Agent 的通知）" else "")
      if (refused == "notifications_disabled") askForNotifications()
      return
    }
    state = next
    log("✓ $what：已发 taku.island.v2（alert=$alert）")
    if (expand) background("展开卡片") { island.expand() } else refreshIsland(delayMs = 500)
  }

  private fun expandCard() {
    if (island.key() == null) return log("展开：还没有弹出的灵动岛")
    background("展开卡片") { island.expand() }
  }

  private fun collapseCard() = background("收起卡片") { island.collapse() }

  private fun clearIsland() {
    island.cancel()
    state = null
    log("✓ 清除：已取消通知，SystemUI 立即收起这条灵动岛")
    refreshIsland(delayMs = 400)
  }

  /** The island card's own buttons and body ([LiveLabIsland.actionIntent]). */
  private fun handleIslandAction(intent: Intent?) {
    if (intent?.action != LiveLabIsland.ACTION_ISLAND) return
    when (intent.getStringExtra(LiveLabIsland.EXTRA_ACTION_KEY)) {
      LiveLabIslandPayloads.ACT_DONE -> { log("卡片按钮「完成」"); toDone() }
      LiveLabIslandPayloads.ACT_STOP -> { log("卡片按钮「停止」"); clearIsland() }
      else -> log("卡片点击 → 打开 Live Lab")
    }
  }

  /** Off the main thread; a no-op once the Activity is gone (the executor is shut down then). */
  private fun work(block: () -> Unit) { runCatching { io.execute(block) } }

  private fun background(what: String, block: () -> JSONObject) {
    work {
      val result = runCatching(block).getOrElse { JSONObject().put("ok", false).put("error", it.javaClass.simpleName) }
      main.post {
        if (isFinishing) return@post
        log((if (result.optBoolean("ok")) "✓ " else "✗ ") + "$what：${result.optString("error").ifEmpty { "ok" }}")
        refreshIsland(delayMs = 300)
      }
    }
  }

  private fun refreshIsland(delayMs: Long = 0) {
    main.postDelayed({
      if (isFinishing) return@postDelayed
      work {
        val can = island.canShow()
        val snapshot = island.state()
        val key = island.key()
        val text = describeIsland(can, snapshot, key)
        main.post { if (!isFinishing) islandStatus.text = text }
      }
    }, delayMs)
  }

  private fun describeIsland(can: JSONObject, snapshot: JSONObject, key: String?): String {
    val lines = mutableListOf<String>()
    if (!can.optBoolean("ok")) {
      lines += "SystemUI 灵动岛：不可用（${can.optString("error")}）"
      lines += "这台镜像没有 Taku SystemUI 灵动岛时，按钮只会发普通通知。"
      return lines.joinToString("\n")
    }
    lines += "SystemUI 灵动岛：${if (can.optBoolean("enabled")) "已开启" else "已关闭（设置 → 显示 → 活动岛）"}" +
      " · 本应用${if (can.optBoolean("customAllowed")) "已授权" else "未授权"}" +
      (if (can.optBoolean("platformSigned")) " · 平台签名" else "")
    lines += "Live Lab 活动：${if (key == null) "无" else "已发布 · ${sceneName()}"}"
    if (snapshot.optBoolean("ok")) {
      val activities = snapshot.optJSONArray("activities")
      val ours = (0 until (activities?.length() ?: 0)).map { activities!!.getJSONObject(it) }.firstOrNull { it.optString("key") == key }
      val presentation = snapshot.optJSONObject("presentation")
      val card = presentation?.optJSONObject("card")?.optString("key")
      val selected = presentation?.optString("selected")
      lines += "SystemUI 收录：${if (ours != null) "是" else if (key != null) "否（看下方诊断）" else "—"} · 共 ${activities?.length() ?: 0} 条活动"
      lines += "呈现：" + when {
        key != null && card == key -> "卡片已展开"
        key != null && selected == key && presentation?.optBoolean("compactVisible") == true -> "胶囊显示在摄像头挖孔"
        card != null && card.isNotEmpty() -> "另一条卡片展开中"
        else -> "胶囊未显示"
      }
      snapshot.optJSONArray("diagnostics")?.let { diag ->
        val mine = (0 until diag.length()).map { diag.opt(it).toString() }.filter { key != null && it.contains(LiveLabIslandPayloads.TAG) }
        if (mine.isNotEmpty()) lines += "诊断：" + mine.takeLast(2).joinToString(" | ").take(200)
      }
    } else {
      lines += "state：${snapshot.optString("error")}"
    }
    return lines.joinToString("\n")
  }

  private fun sceneName(): String = when (state?.scene) {
    LiveLabIslandPayloads.Scene.TASK -> "任务进行中 ${((state?.progress ?: 0.0) * 100).toInt()}%"
    LiveLabIslandPayloads.Scene.FLIGHT -> "航班倒计时 · 登机口 ${state?.gate}"
    LiveLabIslandPayloads.Scene.ALERT -> "提醒态"
    LiveLabIslandPayloads.Scene.DONE -> "完成态"
    null -> "（上次会话留下的）"
  }

  // ---- ② live hosts ----------------------------------------------------------------------------------------------

  private fun openControlCenter() {
    val gate = LiveSurfaceGate(filesDir, LiveSurfaceGate.CONTROL_CENTER).decide()
    LiveControlCenterLauncher.open(this, "livelab")
    log("控制中心：已请求打开（门禁 ${gate.mode.name.lowercase()}:${gate.reason}）")
  }

  private fun openLockCanvas() {
    val gate = LiveSurfaceGate(filesDir, LiveSurfaceGate.LOCK_CANVAS).decide()
    val ok = LiveLockCanvas.show(this)
    log("锁屏画布：${if (ok) "已启动" else "启动失败"}（门禁 ${gate.mode.name.lowercase()}:${gate.reason}；未锁屏时画布会自行退出）")
  }

  private fun openTool(tool: String) {
    val gate = LiveSurfaceGate(filesDir, LiveSurfaceGate.SYS_APPS).decide()
    val ok = LiveSysApps.open(this, tool)
    log("liveapp://$tool：${if (ok) "已打开" else "打开失败"}（门禁 ${gate.mode.name.lowercase()}:${gate.reason}）")
  }

  // ---- ③ live data bus -------------------------------------------------------------------------------------------

  private var pushes = 0

  private fun pushTestData() {
    val bus = LiveData.get(this)
    pushes++
    val now = System.currentTimeMillis()
    val ping = JSONObject().put("n", pushes).put("at", now).put("note", "Live Lab push #$pushes")
    val flight = JSONObject().put("code", "NH968").put("gate", LiveLabIslandPayloads.GATES[pushes % LiveLabIslandPayloads.GATES.size])
      .put("boardsAt", now + 42 * 60_000L)
    val codes = listOf(bus.set(TOPIC_PING, ping.toString(), TEST_TTL_MS), bus.set(TOPIC_FLIGHT, flight.toString(), TEST_TTL_MS))
    log(if (codes.all { it == null }) "✓ 推送：$TOPIC_PING、$TOPIC_FLIGHT（30 分钟后过期）" else "✗ 推送：${codes.filterNotNull()}")
    renderBus()
  }

  private fun clearTestData() {
    val bus = LiveData.get(this)
    val topics = JSONObject(bus.snapshot()).optJSONObject("topics")
    val ours = topics?.keys()?.asSequence()?.filter { it.startsWith(TEST_PREFIX) && topics.optJSONObject(it)?.optString("source") == "app" }?.toList().orEmpty()
    for (topic in ours) bus.set(topic, null, 0)
    log("✓ 清空：${if (ours.isEmpty()) "没有 Live Lab 测试 topic" else ours.joinToString("、")}（broker 的 topic 由 livedata/clear 管）")
    renderBus()
  }

  private fun renderBus() {
    val snapshot = runCatching { JSONObject(LiveData.get(this).snapshot()) }.getOrNull()
    val topics = snapshot?.optJSONObject("topics")
    val names = topics?.keys()?.asSequence()?.toList().orEmpty().sorted()
    val broker = File(File(filesDir, "live_data"), "bus.json")
    val head = "bus.json：${if (broker.isFile) "${broker.length()} B · ${time(broker.lastModified())}" else "还没有（broker 未写过）"}\n" +
      "topics：${names.size}"
    busStatus.text = if (names.isEmpty()) head else head + "\n" + names.joinToString("\n") { name ->
      val item = topics!!.optJSONObject(name)
      val value = item?.opt("value")?.toString().orEmpty().replace('\n', ' ')
      "• $name  [${item?.optString("source")}]  ${value.take(64)}${if (value.length > 64) "…" else ""}"
    }
  }

  // ---- ⑤ Proactive & live subpages ------------------------------------------------------------------------------

  private fun proactive(demo: LiveLabMorph.Demo) {
    val now = System.currentTimeMillis()
    work {
      val request = JSONObject(demo.trigger.toString()).put("data", JSONObject().put(demo.dataTopic, demo.data))
      val envelope = broker("livemorph/trigger", request)
      val refused = LiveLabMorph.refusal(envelope)
      main.post {
        if (isFinishing) return@post
        if (refused == null) {
          val answer = envelope.optJSONObject("result") ?: JSONObject()
          val island = answer.optJSONObject("island")
          morphPath = "broker livemorph/trigger" + if (answer.optBoolean("throttled")) "（冷却中，未重复唤醒）" else ""
          log("✓ livemorph/trigger：broker 已写 morph.scene / morph.context" +
            (if (answer.optBoolean("throttled")) "；同一场景冷却中，未重复唤醒" else "") +
            (island?.let { "；挖孔灵动岛信号 ${if (it.optBoolean("sent")) "已发" else "未发（${it.optString("error")}）"}" } ?: ""))
        } else if (refused.contains("TRUSTED_CALLER_ONLY") || refused == "no_provider" || refused == "LIVE_FAMILY_UNAVAILABLE") {
          morphPath = "本机兜底（broker：$refused）"
          log("… livemorph/trigger 被 broker 拒绝（$refused），改为本机演示同一场景")
          playLocally(demo, now)
        } else {
          morphPath = "未应用（broker：$refused）"
          log("✗ livemorph/trigger：$refused")
        }
        renderMorph()
        refreshIsland(delayMs = 600)
      }
    }
  }

  /** The same scene with no broker: morph.* on the app bus and the island posted in-process. */
  private fun playLocally(demo: LiveLabMorph.Demo, now: Long) {
    val bus = LiveData.get(this)
    val values = LiveLabMorph.localTopics(demo, now) + (demo.dataTopic to demo.data)
    val code = bus.preview(values, demo.ttlMs)
    if (code != null) return log("✗ 本机演示未应用：$code")
    log("✓ 本机演示：已临时显示 morph.scene / morph.context")
    val morph = LiveLabMorph.morph(demo, now) ?: return log("✗ 本机：场景无法转成灵动岛活动")
    val island = LiveMorphIsland(this, preview = true)
    val refused = island.post(morph, now)
    if (refused != null) {
      log("✗ 本机挖孔灵动岛：$refused" + if (refused == "notifications_disabled") "（在系统设置里允许 Taku Agent 的通知）" else "")
      if (refused == "notifications_disabled") askForNotifications()
      return
    }
    log("✓ 本机：已发 taku.island.v2（${demo.name}）")
    work { island.expand() }
  }

  private fun endScene() {
    val bus = LiveData.get(this)
    bus.preview(emptyMap(), 0)
    LiveMorphIsland(this, preview = true).cancel()
    val active = JSONObject(bus.snapshot()).optJSONObject("topics")?.optJSONObject(LiveLabMorph.TOPIC_SCENE)?.optJSONObject("value")
    if (active == null || active.optString("origin") != LiveLabMorph.ORIGIN || !active.has("sceneId") || !active.has("generation")) {
      morphPath = "本机演示已结束"
      log("已清理本机演示。其他场景保持不变。")
      renderMorph()
      refreshIsland(delayMs = 400)
      return
    }
    val args = LiveLabMorph.clearArgs().put("sceneId", active.getString("sceneId")).put("generation", active.getLong("generation"))
    work {
      val refused = LiveLabMorph.refusal(broker("livemorph/clear", args))
      main.post {
        if (isFinishing) return@post
        morphPath = if (refused == null) "已结束" else "broker 未清场（$refused）"
        log(morphPath)
        renderMorph()
        refreshIsland(delayMs = 400)
      }
    }
  }

  private fun morphBrokerStatus() = work {
    val envelope = broker("livemorph/status", JSONObject().put("limit", 5))
    val refused = LiveLabMorph.refusal(envelope)
    main.post {
      if (isFinishing) return@post
      if (refused != null) return@post log("livemorph/status：broker 拒绝（$refused）")
      val answer = envelope.optJSONObject("result") ?: JSONObject()
      val recent = answer.optJSONArray("recent")
      val lines = (0 until (recent?.length() ?: 0)).map { recent!!.getJSONObject(it) }
        .joinToString("；") { "${time(it.optLong("at"))} ${it.optString("scene")} ${it.optString("outcome")}" }
      log("livemorph/status：活跃 ${answer.optJSONObject("active")?.optString("title") ?: "无"} · 最近 ${lines.ifEmpty { "无" }}")
    }
  }

  private fun renderMorph() {
    if (!::morphStatus.isInitialized) return
    val snapshot = runCatching { JSONObject(LiveData.get(this).snapshot()) }.getOrNull()
    val now = System.currentTimeMillis()
    val flight = snapshot?.optJSONObject("topics")?.optJSONObject(LiveLabMorph.TOPIC_FLIGHT) != null
    val focus = snapshot?.optJSONObject("topics")?.optJSONObject(LiveLabMorph.TOPIC_FOCUS) != null
    morphStatus.text = listOf(
      LiveLabMorph.describeScene(snapshot, now),
      "场景数据：${LiveLabMorph.TOPIC_FLIGHT} ${if (flight) "有" else "无"} · ${LiveLabMorph.TOPIC_FOCUS} ${if (focus) "有" else "无"}",
      "挖孔灵动岛（场景）：${if (LiveMorphIsland(this).key() != null || LiveMorphIsland(this, preview = true).key() != null) "已发布" else "无"}",
      "触发路径：$morphPath",
      "活体副屏：Agent 在 src/livehome/subpages/ 新建页面并注册后，主桌面左右一滑即可进入",
    ).joinToString("\n")
  }

  /** A forwarded `haipro` action through Taku's open-access provider; the envelope, or `{ok:false, code}`. Blocking. */
  private fun broker(method: String, args: JSONObject): JSONObject = try {
    contentResolver.call(Uri.parse(OPEN_ACCESS), method, args.toString(), null)?.getString("result")?.let(::JSONObject)
      ?: JSONObject().put("ok", false).put("code", "no_reply")
  } catch (e: IllegalArgumentException) {
    JSONObject().put("ok", false).put("code", "no_provider")
  } catch (e: Exception) {
    JSONObject().put("ok", false).put("code", e.javaClass.simpleName)
  }

  // ---- ④ switches, slots, revert ---------------------------------------------------------------------------------

  private fun masterOn() {
    val flag = File(filesDir, LiveSurfaceGate.MASTER_FLAG)
    val ok = runCatching { if (!flag.exists()) flag.createNewFile(); flag.setLastModified(System.currentTimeMillis()) }.isSuccess
    log(if (ok) "✓ 活体总开关：已开启（$LIVE_HOME_FLAG 已触碰，跳闸的槽位重新武装）；回桌面生效" else "✗ 活体总开关：写不进 $LIVE_HOME_FLAG")
    renderSwitches()
  }

  private fun masterOff() {
    val flag = File(filesDir, LiveSurfaceGate.MASTER_FLAG)
    val ok = runCatching { !flag.exists() || flag.delete() }.getOrDefault(false)
    log(if (ok) "✓ 活体总开关：已关闭，所有活体界面回到原生" else "✗ 活体总开关：删不掉 $LIVE_HOME_FLAG")
    renderSwitches()
  }

  private fun revertToNative() {
    val result = LiveSlots.goldenFallback(filesDir, LiveSlots.ALL, "livelab")
    log(if (result.optBoolean("ok")) "✓ 恢复原版：全部槽位 golden fallback，桌面/控制中心/锁屏/系统工具回到原生（再次开启总开关即恢复）"
      else "✗ 恢复原版：${result.optString("error")}")
    renderSwitches()
  }

  private fun renderSwitches() {
    val lines = mutableListOf<String>()
    lines += "$LIVE_HOME_FLAG：${flagText(LIVE_HOME_FLAG)}"
    lines += "$MINUS_ONE_FLAG：${flagText(MINUS_ONE_FLAG)}"
    val hot = runCatching { JSONObject(HotBundleRuntime.statusJson()) }.getOrNull()
    val plan = hot?.optJSONObject("plan")
    val bundle = plan?.optString("buildId")?.takeIf { it.isNotEmpty() && it != "null" }?.take(12)
    lines += "热更新 / liveui：" + when {
      hot == null -> "读不到"
      !hot.optBoolean("enabled", true) -> "未启用（APK 自带 bundle）"
      else -> "slot ${plan?.optString("slot")?.ifEmpty { null } ?: "builtin"} · build ${bundle ?: "APK"}" +
        (hot.optJSONObject("goldenLock")?.let { " · golden lock：${it.optString("reason")}" } ?: "")
    }
    val slots = runCatching { LiveSlots.list(filesDir, bundle) }.getOrNull()
    if (slots != null) for (i in 0 until slots.length()) {
      val slot = slots.getJSONObject(i)
      lines += "• ${slot.optString("label")}（${slot.optString("id")}）：${slotWord(slot.optString("state"))}"
    }
    switchStatus.text = lines.joinToString("\n")
  }

  private fun flagText(name: String): String {
    val file = File(filesDir, name)
    return if (file.exists()) "开（${time(file.lastModified())}）" else "关"
  }

  private fun slotWord(state: String): String = when (state) {
    "off" -> "off · 总开关关"
    "native" -> "native · 原生（退出或跳闸）"
    "trial" -> "trial · 等首帧"
    "live" -> "live · 活体"
    else -> state
  }

  // ---- common ----------------------------------------------------------------------------------------------------

  private fun reloadCapabilities() {
    work {
      var revision: String? = null
      val label = runCatching {
        val status = LiveCapGateway.call(this, "status")
        revision = status.getString("rootRev")
        val entries = status.getJSONObject("active")
        val names = entries.keys().asSequence().sorted().joinToString(" · ") {
          val enabled = entries.getJSONObject(it).getBoolean("enabled")
          if (enabled) it else "$it（停用）"
        }
        "Broker · #${status.getLong("seq")} · ${entries.length()} 项能力" +
          "\n${status.getString("rootRev")}" + if (names.isEmpty()) "" else "\n$names"
      }.getOrElse { "无法读取 Broker · ${it.message?.take(80) ?: "UNAVAILABLE"}" }
      main.post {
        if (!isFinishing && !isDestroyed) {
          capabilityStatus.text = label
          revision?.let(screenshots::changed)
        }
      }
    }
  }

  private fun refreshAll() {
    reloadCapabilities()
    refreshIsland()
    renderBus()
    renderSwitches()
    renderMorph()
  }

  private fun askForNotifications() {
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
      requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
  }

  private fun log(line: String) {
    logLines.addFirst("${SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())}  $line")
    while (logLines.size > MAX_LOG) logLines.removeLast()
    if (::logView.isInitialized) logView.text = logLines.joinToString("\n")
  }

  private fun time(ms: Long): String = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date(ms))

  // ---- layout ----------------------------------------------------------------------------------------------------

  private fun build(): View {
    val column = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(16), dp(16), dp(32))
    }
    column.addView(text("Live Lab", 28f, FG, bold = true))
    column.addView(text("活体测试台 · 不连电脑，一键弹出原版挖孔灵动岛和各个活体界面", 13f, FG_DIM).apply { setPadding(0, dp(4), 0, dp(12)) })

    column.addView(screenshots.view())
    capabilityStatus = status()
    column.addView(section("LiveOS · 对象能力", capabilityStatus, listOf(
      "刷新生效版本" to ::reloadCapabilities
    )))
    islandStatus = status()
    column.addView(section("① 原版摄像头挖孔灵动岛（SystemUI）", islandStatus, listOf(
      "弹出 · 任务进行中" to { pop(LiveLabIslandPayloads.Scene.TASK) },
      "弹出 · 航班倒计时" to { pop(LiveLabIslandPayloads.Scene.FLIGHT) },
      "更新状态 / 进度" to ::update,
      "切换 · 提醒态" to ::toAlert,
      "切换 · 完成态" to ::toDone,
      "展开卡片" to ::expandCard,
      "收起卡片" to ::collapseCard,
      "清除灵动岛" to ::clearIsland,
      "刷新岛状态" to { refreshIsland() },
    ), accent = ACCENT))

    column.addView(section("② 全机活体宿主", null, listOf(
      "下拉控制中心" to ::openControlCenter,
      "锁屏展示画布" to ::openLockCanvas,
      "liveapp://clock" to { openTool("clock") },
      "liveapp://calc" to { openTool("calc") },
      "liveapp://files" to { openTool("files") },
      "liveapp://settings" to { openTool("settings") },
    )))

    busStatus = status()
    column.addView(section("③ 实时数据总线 livedata", busStatus, listOf(
      "推送测试数据" to ::pushTestData,
      "清空测试数据" to ::clearTestData,
    )))

    switchStatus = status()
    column.addView(section("④ 个人分支 & 活体开关", switchStatus, listOf(
      "恢复出厂原版桌面（Revert）" to ::revertToNative,
      "开启活体总开关" to ::masterOn,
      "关闭活体总开关" to ::masterOff,
      "刷新" to ::renderSwitches,
    ), danger = 0))

    morphStatus = status()
    column.addView(section("⑤ Proactive & 活体副屏一键实测", morphStatus, listOf(
      "模拟 Proactive：东京 NH968 出发场景" to { proactive(LiveLabMorph.flight(System.currentTimeMillis())) },
      "模拟 Proactive：25 分钟深度专注模式" to { proactive(LiveLabMorph.focus(System.currentTimeMillis())) },
      "结束场景并一键清场" to ::endScene,
      "刷新场景状态" to { renderMorph(); morphBrokerStatus() },
    ), accent = ACCENT, danger = 2))

    logView = text("", 12f, FG_DIM).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
    column.addView(section("日志", logView, emptyList()))

    return ScrollView(this).apply {
      setBackgroundColor(BG)
      isFillViewport = true
      addView(column)
      setOnApplyWindowInsetsListener { view, insets ->
        val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars()).let { it.top to it.bottom }
        else @Suppress("DEPRECATION") (insets.systemWindowInsetTop to insets.systemWindowInsetBottom)
        view.setPadding(0, bars.first, 0, bars.second)
        insets
      }
    }
  }

  /** A card: title, optional status text, then the buttons two per row. [danger] marks one button red. */
  private fun section(title: String, status: TextView?, buttons: List<Pair<String, () -> Unit>>, accent: Int = BUTTON, danger: Int = -1): View {
    val card = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14), dp(14), dp(14), dp(14))
      background = GradientDrawable().apply { setColor(CARD); cornerRadius = dp(20).toFloat() }
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
    }
    card.addView(text(title, 16f, FG, bold = true))
    status?.let { card.addView(it) }
    buttons.chunked(2).forEachIndexed { row, pair ->
      val line = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
      }
      pair.forEachIndexed { col, (label, action) ->
        val index = row * 2 + col
        line.addView(button(label, if (index == danger) DANGER else accent, action).apply {
          layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (col == 1) marginStart = dp(8) }
        })
      }
      if (pair.size == 1) line.addView(View(this), LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
      card.addView(line)
    }
    return card
  }

  private fun button(label: String, color: Int, action: () -> Unit): TextView = text(label, 14f, if (color == ACCENT) Color.BLACK else FG, bold = true).apply {
    gravity = Gravity.CENTER
    maxLines = 2
    setPadding(dp(8), 0, dp(8), 0)
    val shape = GradientDrawable().apply { setColor(color); cornerRadius = dp(14).toFloat() }
    background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
    isClickable = true
    isFocusable = true
    contentDescription = label
    setOnClickListener {
      try { action() } catch (e: RuntimeException) { log("✗ $label：${e.javaClass.simpleName}: ${e.message?.take(80)}") }
    }
  }

  private fun status(): TextView = text("…", 13f, FG_DIM).apply {
    setPadding(0, dp(6), 0, dp(2))
    setLineSpacing(0f, 1.15f)
  }

  private fun text(value: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
    text = value
    setTextColor(color)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    if (bold) typeface = Typeface.DEFAULT_BOLD
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  companion object {
    const val LIVE_HOME_FLAG = LiveSurfaceGate.MASTER_FLAG
    const val MINUS_ONE_FLAG = "minus_one_surface"
    const val TEST_PREFIX = "livelab."
    const val TOPIC_PING = "livelab.ping"
    const val TOPIC_FLIGHT = "livelab.flight"
    const val TEST_TTL_MS = 30 * 60_000L
    const val OPEN_ACCESS = "content://org.agentos.assistant.open-access"
    private const val REQUEST_NOTIFICATIONS = 7301
    private const val MAX_LOG = 60
    private const val BG = 0xFF0B0B0E.toInt()
    private const val CARD = 0xFF17171C.toInt()
    private const val BUTTON = 0xFF2A2A31.toInt()
    private const val ACCENT = 0xFF8BF0BA.toInt()
    private const val DANGER = 0xFF8A2C2C.toInt()
    private const val FG = 0xFFFFFFFF.toInt()
    private const val FG_DIM = 0xB8FFFFFF.toInt()
  }
}
