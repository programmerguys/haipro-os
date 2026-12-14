package org.agentos.agent.bridge.regions

import android.content.Context
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.AtomicFile
import android.util.Log
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime
import org.agentos.agent.bridge.hotbundle.HotBundleSlotManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** No JS bundle upload, compiler daemon, shared VM mutation or secondary ReactHost.
 * Each target owns a complete signed program, an independent worker and a native display lease. */
object RegionRuntime {
  val names = setOf("home", "feed", "feed.end", "chat")
  @Volatile var chatTarget = "chat"
    private set
  @Volatile internal var retired = false
    private set
  private val main by lazy { Handler(Looper.getMainLooper()) }

  fun routeChat(target: String) {
    require(target == "chat" || RegionIdentity.personal(target)) { "BAD_CHAT_TARGET" }
    if (target == chatTarget) return
    chatTarget = target
    main.post { changed("chat") }
  }

  internal fun releaseChat(target: String) {
    if (target != "chat" && chatTarget == target) routeChat("chat")
  }

  private fun discover(context: Context): Set<String> {
    val ids = File(context.noBackupFilesDir, "live-regions/v1").listFiles().orEmpty()
      .filter { RegionIdentity.personal(it.name) && it.isDirectory &&
        File(it, "slots/" + HotBundleSlotManager.STATE_FILE).isFile }
      .map { it.name }.sorted()
    return names + ids
  }
  private val observations = CopyOnWriteArraySet<(String) -> Unit>()

  /** Read verified last-good records only. Never start a sandbox or promote a pending revision. */
  fun catalog(context: Context): List<RegionSummary> {
    require(Looper.myLooper() !== Looper.getMainLooper()) { "WORKER_REQUIRED" }
    if (!HotBundleRuntime.regionsAllowed()) return names.map { RegionSummary.absent(it) }
    return discover(context).map { target ->
      runCatching { channel(context, target).summary() }.getOrElse { RegionSummary.absent(target) }
    }
  }

  /** Subscribers receive an invalidation on main. They fetch catalog on a worker when needed. */
  fun observe(listener: (String) -> Unit): () -> Unit {
    observations.add(listener)
    return { observations.remove(listener) }
  }

  /** Only installed opt-in programs listen for foreground opportunities. No network or AI turn. */
  fun listenForHome(context: Context, revisions: Map<String, String>): () -> Unit {
    val ends = revisions.mapNotNull { (id, revision) ->
      if (RegionIdentity.personal(id)) runCatching { channel(context, id).onHome(revision) }.getOrNull() else null
    }
    return { ends.forEach { it() } }
  }

  internal fun changed(target: String) {
    observations.forEach { observer -> runCatching { observer(target) } }
  }

  private val channels = mutableMapOf<String, RegionChannel>()
  @Synchronized internal fun channel(context: Context, name: String): RegionChannel {
    require(RegionIdentity.valid(name)) { "UNKNOWN_TARGET" }
    return channels.getOrPut(name) { RegionChannel(context.applicationContext, name) }
  }

  internal fun checkInBackground(context: Context, target: String, revision: String,
    accept: (JSONObject, () -> Unit) -> Unit) {
    channel(context, target).call("tick", JSONObject().put("base", revision), accept = accept)
  }

  fun call(context: Context, method: String, args: JSONObject, publisher: JSONObject? = null): JSONObject {
    require(Looper.myLooper() !== Looper.getMainLooper()) { "WORKER_REQUIRED" }
    if (method == "list") {
      val entries = catalog(context)
      return JSONObject().put("targets", JSONArray(entries.map { it.target })).put("mode", "isolated-program")
        .put("chatTarget", chatTarget).put("newTarget", "cap.<slug>")
        .put("programs", JSONArray().also { out -> entries.forEach { out.put(it.json()) } })
    }
    val name = args.optString("target", "feed")
    require(RegionIdentity.valid(name)) { "UNKNOWN_TARGET" }
    if (method == "runNow") {
      check(HotBundleRuntime.regionsAllowed()) { "RECOVERY_LOCKED" }
      return RegionBackground.runNow(context, name, args.getString("base"))
    }
    require(method != "tick") { "UNKNOWN_METHOD" }
    return channel(context, name).call(method, args, publisher)
  }

  fun retire(context: Context?) {
    val retiring = synchronized(this) { retired = true; channels.values.toList() }
    retiring.forEach { it.retire() }
    context?.let { runCatching { RegionBackground.clearAll(it) } }
    routeChat("chat")
  }
}

internal class RegionChannel(private val context: Context, private val name: String) {
  private val main = Handler(Looper.getMainLooper())
  // A library of saved programs must not reserve one live thread per installed item.
  private val worker = ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
    Thread(task, "Region-$name").apply { isDaemon = true }
  }.apply { allowCoreThreadTimeOut(true) }
  private val directory = File(context.noBackupFilesDir, "live-regions/v1/$name")
  private val slotDir = File(directory, "slots")
  private val slots by lazy { RegionSlots(slotDir) }
  private val catalogLock = Any()
  private var summaryCache: RegionSummary? = null
  private var summaryEpoch = 0L
  private val evaluator = RegionEvaluator(context)
  @Volatile private var owner: RegionMount? = null // main only
  private var running: RegionSlots.Candidate? = null // worker only
  private var rendered: RegionScene? = null
  private var business = JSONObject()
  private var memory = JSONObject()
  private var lastFailure = ""
  private data class Drag(val view: RegionMount, val version: String, val epoch: Long, val id: String,
    val x: Float, val y: Float, val generation: Long, val lease: RegionDragProcess)
  private val latestDrag = java.util.concurrent.atomic.AtomicReference<Drag?>()
  private val seeking = AtomicBoolean(false)
  private var lastAction = ""
  private var actions = 0L
  private var lastEffect: JSONObject? = null
  private var liveKey = ""
  @Volatile private var watchEpoch = 0L
  private var stopWatch: (() -> Unit)? = null
  private var syncRevision: String? = null
  private var renderCount = 0L
  private var refreshCount = 0L
  private var lastEvalNs = 0L
  private var fingerprint: String? = null
  private var currentSurface = if (name == "chat") "chat" else "home"
  private data class Projection(
    val scene: RegionScene? = null, val attention: RegionAttention? = null,
    val fingerprint: String? = null, val notice: JSONObject? = null, val memory: JSONObject? = null,
    val sampledAt: Long = 0L,
  )
  private var committed = Projection()
  private var lastCommit = 0L
  private var lastChange: JSONObject? = null
  private fun stamp() = android.os.SystemClock.elapsedRealtimeNanos()
  private var saved = false
  private val enabled = AtomicBoolean(true)
  private val changing = AtomicBoolean(false)
  @Volatile private var mountGeneration = 0L

  private fun <T> ui(block: () -> T): T {
    val task = FutureTask(block)
    main.post(task)
    return try { task.get(900, TimeUnit.MILLISECONDS) } catch (error: Exception) {
      task.cancel(false)
      throw error
    }
  }

  private fun allowed(): Boolean = !RegionRuntime.retired && enabled.get() && HotBundleRuntime.regionsAllowed()
  private fun active() = running?.buildId ?: "builtin"
  private fun source(program: String?): String {
    if (program == null) return ""
    val obj = JSONObject(program)
    require(obj.getInt("abi") == 1 && obj.getString("target") == name) { "DOMAIN_MISMATCH" }
    return obj.getString("source")
  }
  private fun unit(source: String, title: String? = null) = JSONObject().put("abi", 1).put("target", name)
    .put("source", source).apply { if (title != null) put("title", title) }.toString()

  fun summary(): RegionSummary {
    // Do not create trust records for an as-yet unused or incomplete region.
    if (!enabled.get() || !File(slotDir, HotBundleSlotManager.STATE_FILE).isFile ||
      !File(slotDir, "region.ed25519").isFile || File(slotDir, HotBundleSlotManager.DISABLED_FILE).exists())
      return RegionSummary.absent(name)
    val epoch = synchronized(catalogLock) {
      summaryCache?.let { return it }
      summaryEpoch
    }
    // Do not acquire the slot lock while holding catalogLock. A cold-start rollback
    // can invalidate the metadata from inside a slot transaction.
    val verified = slots.current()
    return synchronized(catalogLock) {
      summaryCache?.let { return it }
      if (epoch != summaryEpoch) return RegionSummary.absent(name)
      RegionSummary.read(name, verified, runCatching { read("summary") }.getOrNull())
        .also { summaryCache = it }
    }
  }

  private fun updateSummary(candidate: RegionSlots.Candidate, scene: RegionScene?) {
    synchronized(catalogLock) {
      val previous = summaryCache
      val next = RegionSummary.rendered(name, candidate.buildId, candidate.program, scene, previous)
      if (next == previous) return
      summaryCache = next
      summaryEpoch++
      // This is an auxiliary name, never an installation or permission record.
      runCatching { write("summary", next.json()) }
    }
    main.post { RegionRuntime.changed(name) }
  }

  private fun file(key: String) = AtomicFile(File(directory, key + ".json"))
  private fun read(key: String): JSONObject {
    val f = file(key)
    return try { JSONObject(String(f.readFully(), Charsets.UTF_8)) }
    catch (_: java.io.FileNotFoundException) { JSONObject() }
  }
  private fun write(key: String, value: JSONObject) {
    check(directory.isDirectory || directory.mkdirs()) { "REGION_STORAGE" }
    val out = file(key)
    val stream = out.startWrite()
    try {
      stream.write(value.toString().toByteArray())
      out.finishWrite(stream)
    } catch (e: Exception) { out.failWrite(stream); throw e }
  }

  /** A new APK/root may remount this projection. It cannot acquire a previous window's callbacks. */
  fun mount(view: RegionMount) {
    owner = view
    val generation = ++mountGeneration
    worker.execute {
      if (!directory.isDirectory || !allowed()) return@execute
      runCatching {
        if (!ui { owner === view && generation == mountGeneration && view.available() }) return@runCatching
        ensureStarted()
        if (running?.program != null) {
          currentSurface = ui { view.surface }
          refresh(view)
        }
      }.onFailure { failed(it) }
    }
  }

  fun unmount(view: RegionMount) {
    if (owner === view) {
      owner = null
      mountGeneration++
      worker.execute { if (owner == null) stopFacts() }
    }
  }

  fun retire() {
    enabled.set(false)
    worker.execute { stopFacts() }
    main.post { owner?.retire(); RegionRuntime.changed(name) }
  }

  fun input(view: RegionMount, version: String, hit: String) {
    if (version.isBlank() || changing.get()) return
    val generation = mountGeneration
    worker.execute {
      runCatching {
        if (allowed() && active() == version && ui {
          generation == mountGeneration && owner === view && view.available() && view.displayed == version
        }) {
          action(view, hit)
        }
      }.onFailure { failed(it) }
    }
  }

  /** At most one in-flight isolated evaluation and the most recent pointer sample. */
  fun preview(view: RegionMount, version: String, epoch: Long, id: String, x: Float, y: Float,
    lease: RegionDragProcess) {
    if (view !== owner || version.isEmpty() || changing.get()) return
    latestDrag.set(Drag(view, version, epoch, id, x, y, mountGeneration, lease))
    drainDrag()
  }

  private fun dragScene(record: String, width: Int, id: String, x: Double, y: Double, drag: Drag? = null): RegionScene {
    val base = requireNotNull(rendered) { "NO_PROGRAM" }
    require(x in 0.0..1.0 && y in 0.0..1.0 &&
      base.hits.any { it.id == id && it.gesture == "drag" }) { "INVALID_DRAG" }
    val pointer = JSONObject().put("id", id).put("x", x).put("y", y)
    val projection = evaluate(record, width, business, pointer = pointer, drag = drag)
    val scene = requireNotNull(projection.scene) { "NO_PROGRAM" }
    check(scene.height == base.height) { "PREVIEW_RESIZE" }
    return scene
  }

  private fun drainDrag() {
    if (!seeking.compareAndSet(false, true)) return
    worker.execute {
      val sample = latestDrag.getAndSet(null)
      try {
        if (sample == null) return@execute
        if (!allowed() || sample.version != active() || sample.generation != mountGeneration) {
          sample.lease.close()
          return@execute
        }
        val current = running ?: return@execute
        val record = current.program ?: return@execute
        val width = ui {
          if (sample.view === owner && sample.view.owns(sample.lease, sample.epoch, sample.version))
            sample.view.dpWidth else 0
        }
        if (width <= 0 || !current.isCurrent()) {
          sample.lease.close()
          return@execute
        }
        val scene = dragScene(record, width, sample.id, sample.x.toDouble(), sample.y.toDouble(), sample)
        if (!allowed() || !RegionPublisher.permitted(context, JSONObject(record))) {
          sample.lease.close()
          return@execute
        }
        ui {
          if (sample.view === owner && sample.generation == mountGeneration && enabled.get() &&
            sample.view.owns(sample.lease, sample.epoch, sample.version))
            sample.view.preview(sample.epoch, sample.version, scene)
        }
      } catch (failure: Exception) {
        sample?.lease?.close()
        if (failure.message != "REGION_CANCELLED") failed(failure)
      } finally {
        seeking.set(false)
        if (latestDrag.get() != null) drainDrag()
      }
    }
  }

  private fun failed(t: Throwable) {
    lastFailure = (t.cause?.message ?: t.message ?: "REGION_FAILURE")
      .takeIf { it.matches(Regex("[A-Za-z0-9_.: -]{1,130}")) } ?: "REGION_FAILURE"
    Log.w("LiveRegion", "target=$name error=$lastFailure")
  }

  private fun launch(cold: Boolean = false): RegionSlots.Candidate {
    val rollback: (String) -> Unit = { reason ->
      Log.w("LiveRegion", "target=$name rollback=$reason")
      synchronized(catalogLock) { summaryCache = null; summaryEpoch++ }
      main.post { RegionRuntime.changed(name) }
    }
    val candidate = if (cold) slots.start(rollback) else slots.launch(rollback)
    if (running !== candidate) stopFacts()
    running = candidate
    val recovered = synchronized(catalogLock) {
      if (summaryCache?.revision?.let { it != candidate.buildId } == true) {
        summaryEpoch++
        summaryCache = null
        true
      } else false
    }
    if (recovered && !candidate.trial) main.post { RegionRuntime.changed(name) }
    return candidate
  }

  private fun ensureStarted() {
    if (!saved) {
      business = read("business")
      memory = read("memory")
      saved = true
    }
    if (running == null) {
      val restored = launch(cold = true)
      if (!restored.trial && restored.program != null) reconcile(restored)
    }
  }

  // Programs may initialize missing fields. Only a real, verified action can replace existing values.
  private fun merge(changes: JSONObject, action: Boolean): JSONObject {
    val copy = JSONObject(business.toString())
    for (key in changes.keys()) if (action || !copy.has(key)) copy.put(key, changes.get(key))
    require(copy.toString().toByteArray().size <= 16384) { "REGION_STATE" }
    return copy
  }

  /** Never evaluate, load configuration or open a content provider on the UI thread. */
  private fun evaluate(program: String?, width: Int, state: JSONObject, event: String? = null,
    background: Boolean = false, snapshot: RegionInputSpec.Facts? = null, passive: Boolean = false,
    pointer: JSONObject? = null, drag: Drag? = null): Projection {
    if (source(program).isEmpty()) return Projection()
    val unit = JSONObject(requireNotNull(program))
    check(RegionPublisher.permitted(context, unit)) { "PERMISSION_DENIED" }
    val config = unit.optJSONObject("inputs") ?: JSONObject()
    val selected = snapshot ?: RegionInputs.snapshot(context, config)
    val batteryFact = if (selected.data.has("battery")) selected.data.get("battery") else {
      val battery = context.getSystemService(BatteryManager::class.java)
      val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
      if (level in 0..100) JSONObject().put("percent", level).put("charging", battery?.isCharging == true) else JSONObject.NULL
    }
    val surface = if (passive) "suggestion" else if (background) "background" else currentSurface
    val facts = JSONObject().put("width", width).put("state", state).put("now", System.currentTimeMillis())
      .put("event", if (event == null) JSONObject.NULL else JSONObject().put("id", event))
      .put("drag", pointer ?: JSONObject.NULL)
      .put("surface", surface).put("background", background).put("facts", selected.data).put("memory", memory)
      .put("battery", batteryFact)
    val started = android.os.SystemClock.elapsedRealtimeNanos()
    val executable = RegionRecipe.executable(unit)
    val result = if (drag == null) JSONObject(evaluator.evaluate(executable, facts.toString())) else {
      check(pointer != null && event == null && !passive && !background) { "INVALID_DRAG" }
      val key = RegionDragKey(name, drag.version, drag.view.instance, drag.epoch, drag.id, drag.generation)
      JSONObject(drag.lease.evaluate(key, executable, facts.toString()))
    }
    lastEvalNs = android.os.SystemClock.elapsedRealtimeNanos() - started
    renderCount++
    if (!result.has("state")) result.put("state", state)
    val suggested = if (unit.optBoolean("automatic"))
      RegionAttention.parse(result.optJSONObject("attention"), System.currentTimeMillis()) else null
    if (background) {
      val next = result.optJSONObject("memory")
      if (result.has("memory")) require(next != null && next.toString().toByteArray().size <= 4096) { "BACKGROUND_MEMORY" }
      return Projection(attention = suggested, notice = result.optJSONObject("notice"), memory = next,
        sampledAt = facts.getLong("now"))
    }
    val scene = RegionScene.parse(result, width.toFloat())
    require(scene.height <= if (surface == "chat") 168 else 480) { "REGION_HEIGHT" }
    require(scene.hits.all { it.w >= 40 && it.h >= 40 }) { "HIT_TOO_SMALL" }
    // Only the caller that also commits this exact frame can publish its proposal.
    return Projection(scene, suggested, selected.fingerprint)
  }

  private fun permitted(unit: JSONObject, revision: String): Boolean {
    if (RegionPublisher.permitted(context, unit)) return true
    worker.execute {
      if (active() != revision) return@execute
      stopFacts()
      syncRevision = null
      RegionBackground.clear(context, name)
      if (RegionAttention.publish(context, name, revision, null)) main.post { RegionRuntime.changed(name) }
      main.post { if (owner?.displayed == revision) owner?.retire() }
    }
    return false
  }

  private fun reconcile(candidate: RegionSlots.Candidate) {
    if (syncRevision == candidate.buildId) return
    val recipe = candidate.program?.let(::JSONObject)
    val schedule = recipe?.optJSONObject("background") ?: JSONObject()
    if (allowed() && (recipe == null || permitted(recipe, candidate.buildId))) {
      RegionBackground.sync(context, name, candidate.buildId, schedule)
      syncRevision = candidate.buildId
    }
  }

  private fun publishSuggestion(candidate: RegionSlots.Candidate, suggestion: RegionAttention?) {
    if (RegionAttention.publish(context, name, candidate.buildId, suggestion))
      main.post { RegionRuntime.changed(name) }
  }

  private fun stopFacts() {
    watchEpoch++
    stopWatch?.invoke()
    stopWatch = null
    liveKey = ""
  }

  private fun watch(candidate: RegionSlots.Candidate, generation: Long) {
    val key = candidate.buildId + ":" + generation
    if (key == liveKey) return
    stopFacts()
    if (generation != mountGeneration || owner == null || !allowed()) return
    val config = candidate.program?.let(::JSONObject)?.optJSONObject("inputs") ?: return
    val token = watchEpoch
    liveKey = key
    val queued = AtomicBoolean(false)
    fun signal() {
      if (!queued.compareAndSet(false, true)) return
      worker.execute {
        queued.set(false)
        if (token != watchEpoch || generation != mountGeneration || candidate !== running || !allowed()) return@execute
        val view = owner ?: return@execute
        runCatching {
          if (!ui { view.available() }) return@runCatching
          if (ui { view.touching }) error("INPUT_BUSY")
          val next = RegionInputs.snapshot(context, config)
          if (next.fingerprint != fingerprint) {
            refresh(view, next)
            refreshCount++
          }
        }.onFailure { problem ->
          if ((problem.cause ?: problem).message == "INPUT_BUSY") {
            main.postDelayed({ if (token == watchEpoch && generation == mountGeneration) signal() }, 120)
          } else failed(problem)
        }
      }
    }
    val unit = JSONObject(requireNotNull(candidate.program))
    stopWatch = RegionInputs.watch(context, config, { permitted(unit, candidate.buildId) }, ::signal)
  }

  /** Passive reads cannot send a notification, replay a click or acquire a screen. */
  fun onHome(expected: String): () -> Unit {
    val open = AtomicBoolean(true)
    val queued = AtomicBoolean(false)
    var cancel: (() -> Unit)? = null // worker only
    worker.execute {
      if (!open.get() || !allowed()) return@execute
      runCatching {
        val recipe = slots.current() ?: return@runCatching
        if (org.agentos.agent.bridge.hotbundle.sha256Hex(recipe.toByteArray()) != expected) return@runCatching
        val unit = JSONObject(recipe)
        if (!unit.optBoolean("automatic")) return@runCatching
        val config = unit.optJSONObject("inputs") ?: return@runCatching
        cancel = RegionInputs.watch(context, config, { permitted(unit, expected) }) {
          if (open.get() && queued.compareAndSet(false, true)) worker.execute check@{
            queued.set(false)
            if (!open.get() || owner != null || !allowed()) return@check
            runCatching {
              ensureStarted()
              val candidate = running ?: return@check
              if (candidate.buildId != expected || !candidate.isCurrent()) return@check
              val projection = evaluate(candidate.program, 0, business, background = true, passive = true)
              if (open.get() && owner == null && allowed() && candidate.isCurrent())
                publishSuggestion(candidate, projection.attention)
            }.onFailure { failed(it) }
          }
        }
      }.onFailure { failed(it) }
    }
    return {
      open.set(false)
      worker.execute { cancel?.invoke() }
    }
  }

  private fun invoke(args: JSONObject): JSONObject {
    val candidate = requireNotNull(running) { "NO_PROGRAM" }
    val signed = JSONObject(requireNotNull(candidate.program) { "NO_PROGRAM" })
    require(RegionIdentity.personal(name) && candidate.isCurrent() &&
      summary().revision == candidate.buildId && summary().installed) { "STALE_REVISION" }
    check(permitted(signed, candidate.buildId)) { "PERMISSION_DENIED" }
    val function = RegionRecipe.callable(signed, args.getString("tool"))
    val params = args.getJSONObject("args")
    require(params.toString().toByteArray().size <= 8192) { "TOOL_INPUT_TOO_LARGE" }
    val facts = RegionInputs.read(context, signed.optJSONObject("inputs") ?: JSONObject())
    val input = JSONObject().put("args", params).put("now", System.currentTimeMillis())
      .put("state", business).put("memory", memory).put("facts", facts)
      .put("surface", "tool").put("event", JSONObject.NULL)
    val result = JSONObject(evaluator.evaluate(function, input.toString()))
    check(result.has("value") && result.toString().toByteArray().size <= 16384) { "INVALID_TOOL_RESULT" }
    check(allowed() && candidate.isCurrent()) { "STALE_REVISION" }
    return JSONObject().put("target", name).put("revision", candidate.buildId)
      .put("tool", args.getString("tool")).put("value", result.get("value"))
  }

  private fun tick(accept: (JSONObject, () -> Unit) -> Unit): JSONObject {
    val candidate = requireNotNull(running) { "NO_PROGRAM" }
    val unit = JSONObject(requireNotNull(candidate.program) { "NO_PROGRAM" })
    require(unit.has("background") && candidate.isCurrent() && summary().revision == candidate.buildId) { "INACTIVE_SCHEDULE" }
    val until = unit.getJSONObject("background").optLong("until", Long.MAX_VALUE)
    check(System.currentTimeMillis() < until) { "BACKGROUND_EXPIRED" }
    val result = evaluate(candidate.program, 0, business, background = true)
    check(allowed() && candidate.isCurrent()) { "STALE_REVISION" }
    val output = JSONObject().put("revision", active()).put("sampledAt", result.sampledAt)
      .put("background", unit.getJSONObject("background"))
      .put("notice", result.notice ?: JSONObject.NULL)
    val delivery = unit.getJSONObject("background").getString("delivery")
    RegionSchedule.notice(output, delivery, System.currentTimeMillis())
    check(System.currentTimeMillis() < until) { "BACKGROUND_EXPIRED" }
    check(permitted(unit, candidate.buildId)) { "PERMISSION_DENIED" }
    val next = result.memory
    val changed = next != null && next.toString() != memory.toString()
    accept(output) {
      check(enabled.get() && !RegionRuntime.retired && candidate === running) { "STALE_REVISION" }
      check(System.currentTimeMillis() < until) { "BACKGROUND_EXPIRED" }
      if (next != null && changed) {
        write("memory", next)
        memory = next
      }
      publishSuggestion(candidate, result.attention)
    }
    if (changed) owner?.let { view -> if (ui { owner === view && view.available() && !view.touching })
      runCatching { refresh(view) }.onFailure { failed(it) } }
    return output
  }

  private fun target(): RegionMount = ui {
    val v = owner
    check(v != null && v.available()) { "TARGET_NOT_VISIBLE" }
    check(!v.touching) { "INPUT_BUSY" }
    v
  }

  /** The watchdog is independent of both this worker and the sandbox. Do not report a hidden frame. */
  private fun show(view: RegionMount, projection: Projection, candidate: RegionSlots.Candidate, width: Int,
    generation: Long = mountGeneration) {
    val scene = projection.scene
    val done = CountDownLatch(1)
    var at = 0L
    check(allowed()) { "RECOVERY_LOCKED" }
    check(candidate.program == null || candidate.isCurrent()) { "STALE_COMMIT" }
    ui {
      check(enabled.get() && !view.touching) { "INPUT_BUSY" }
      check(generation == mountGeneration && owner === view && view.available() && view.dpWidth == width) { "LOST_TARGET" }
      view.display(scene, candidate.buildId) { stamp -> at = stamp; done.countDown() }
    }
    if (!done.await(1450, TimeUnit.MILLISECONDS)) {
      // A detached or resized view no longer owns the callback. A live target which
      // missed its frame deadline, in contrast, failed the actual presentation test.
      check(allowed()) { "RECOVERY_LOCKED" }
      check(ui { generation == mountGeneration && owner === view && view.available() && view.dpWidth == width }) { "LOST_TARGET" }
      error("REGION_FRAME_TIMEOUT")
    }
    check(allowed() && ui { generation == mountGeneration && owner === view && view.available() && view.displayed == candidate.buildId && view.dpWidth == width }) { "LOST_TARGET" }
    check(candidate.commit()) { "STALE_COMMIT" }
    lastCommit = at
    val matched = RegionMotion.matches(rendered?.nodes.orEmpty(), scene?.nodes.orEmpty())
    committed = projection
    fingerprint = projection.fingerprint
    rendered = scene
    updateSummary(candidate, scene)
    // Ancillary projections can fail independently after the signed slot has committed.
    runCatching {
      reconcile(candidate)
      publishSuggestion(candidate, projection.attention)
      watch(candidate, generation)
    }.onFailure { failed(it) }
    if (scene == null) RegionRuntime.releaseChat(name)
    Log.i("LiveRegion", "target=$name revision=${candidate.buildId} view=${view.instance} frame=$at matched=$matched nodes=${scene?.nodes?.size ?: 0}")
  }

  private fun refresh(view: RegionMount, snapshot: RegionInputSpec.Facts? = null) {
    val generation = mountGeneration
    val candidate = running ?: return
    val width = ui { view.dpWidth }
    val frame = try { evaluate(candidate.program, width, business, snapshot = snapshot) } catch (e: Exception) {
      // A program authored for Home may not yet supply a compact layout. Never poison a
      // working revision just because a second surface cannot display it.
      if (view.isChat && RegionIdentity.personal(name)) RegionRuntime.releaseChat(name)
      else recover(view, candidate, e)
      throw e
    }
    val scene = frame.scene
    // Identical geometry and actions require neither layout nor a new frame receipt.
    if (snapshot != null && scene != null && scene.nodes == rendered?.nodes && scene.hits == rendered?.hits &&
      scene.height == rendered?.height && ui { view.displayed == candidate.buildId && owner === view &&
        view.available() && generation == mountGeneration && !view.touching }) {
      fingerprint = frame.fingerprint
      committed = frame
      rendered = scene
      publishSuggestion(candidate, frame.attention)
    } else show(view, frame, candidate, width, generation)
    if (scene != null) business = merge(scene.state, false)
  }

  private fun recover(view: RegionMount, bad: RegionSlots.Candidate, failure: Exception) {
    failed(failure)
    if (failure.message == "PERMISSION_DENIED") {
      bad.program?.let { permitted(JSONObject(it), bad.buildId) }
      return
    }
    // A transient bind failure on an already committed program leaves its frame and
    // lease intact. If the watchdog won, isCurrent is false and we reload last_good.
    if (!bad.fail(failure) && bad.isCurrent()) return
    running = null
    if (!allowed()) return
    val fallback = launch()
    try {
      // A DOWN may have arrived after preflight but before display. In that case
      // the previous frame is still current. Don't cancel its gesture or blank it.
      if (lastCommit > 0 && ui {
        owner === view && view.displayed == fallback.buildId && view.frameAt == lastCommit
      }) {
        reconcile(fallback)
        watch(fallback, mountGeneration)
        return
      }
      rendered = null
      lastCommit = 0
      val width = ui { view.dpWidth }
      val back = evaluate(fallback.program, width, business)
      show(view, back, fallback, width)
    } catch (_: Exception) {
      main.post { if (owner === view) view.retire() }
    }
  }

  /** Trial actions cannot become votes, purchases, or other live events. Return a view of each
   * resulting scene so the author can check the answer without changing the owner's data. */
  private fun exercise(signed: String, initial: RegionScene?, width: Int, initialState: JSONObject, tests: JSONArray): JSONArray {
    require(tests.length() <= 4) { "TOO_MANY_TESTS" }
    val checks = JSONArray()
    var scene = initial
    var state = initialState
    for (i in 0 until tests.length()) {
      val id = tests.getString(i)
      require(scene?.hits?.any { it.id == id && it.gesture != "drag" } == true) { "TEST_HIT_MISSING" }
      val next = requireNotNull(evaluate(signed, width, state, id).scene) { "NO_PROGRAM" }
      val nextState = JSONObject(state.toString())
      for (key in next.state.keys()) nextState.put(key, next.state.get(key))
      require(nextState.toString().toByteArray().size <= 16384) { "REGION_STATE" }
      val texts = next.nodes.filter { it.kind == "text" && !it.sensitive && it.mayPaint(next.width, next.height.toFloat()) }
        .take(32).map { it.text.take(128) }
      checks.put(JSONObject().put("hit", id).put("signature", next.signature)
        .put("texts", JSONArray(texts)).put("hits", JSONArray(next.hits.map { it.id })))
      state = nextState
      scene = next
    }
    return checks
  }

  private fun activate(view: RegionMount, next: String, tests: JSONArray, requested: Long): JSONArray {
    val generation = mountGeneration
    val prev = running?.program ?: unit("")
    val width = ui { view.dpWidth }
    require(tests.length() <= 4) { "TOO_MANY_TESTS" }
    val (staged, preview) = slots.stageChecked(next) { signed ->
      val frame = evaluate(signed, width, business)
      val scene = frame.scene
      val initialized = if (scene == null) business else merge(scene.state, false)
      val checks = exercise(signed, scene, width, initialized, tests)
      check(generation == mountGeneration && target() === view && ui { view.dpWidth == width }) { "LOST_TARGET" }
      Triple(frame, initialized, checks)
    }
    var promoted: RegionSlots.Candidate? = null
    try {
      val (frame, initialized, checks) = preview
      val signed = slots.prepared(staged)
      check(next == signed) { "STAGED_BYTES_CHANGED" }
      // Save the inverse before promotion. A power loss retains the previous inverse too.
      val journal = read("undo")
      val previous = JSONObject().put(staged, prev)
      if (journal.has(active())) previous.put(active(), journal.getString(active()))
      write("undo", previous)
      check(generation == mountGeneration && target() === view && ui { view.dpWidth == width }) { "LOST_TARGET" }
      val prepared = stamp()
      val candidate = launch().requirePromotion(staged, signed)
      promoted = candidate
      show(view, frame, candidate, width, generation)
      lastEffect = null
      business = initialized
      lastChange = JSONObject().put("revision", candidate.buildId).put("instance", view.instance)
        .put("requestNs", requested).put("preparedNs", prepared).put("frameAckNs", lastCommit)
        .put("acceptedNs", stamp()).put("programBytes", next.toByteArray().size)
      lastAction = ""
      lastFailure = ""
      return checks
    } catch (e: Exception) {
      if (promoted != null) recover(view, promoted, e)
      else {
        slots.abandon(staged)
        failed(e)
      }
      throw e
    }
  }

  private fun action(view: RegionMount, id: String) {
    val generation = mountGeneration
    val candidate = requireNotNull(running) { "NO_PROGRAM" }
    val current = requireNotNull(rendered) { "NO_PROGRAM" }
    require(current.hits.any { it.id == id && it.gesture != "drag" }) { "UNKNOWN_HIT" }
    val width = ui { view.dpWidth }
    check(ui { view.displayed == candidate.buildId }) { "STALE_VIEW" }
    val before = committed
    val frame = try { evaluate(candidate.program, width, business, id) }
    catch (e: Exception) { recover(view, candidate, e); throw e }
    val next = merge(requireNotNull(frame.scene).state, true)
    try {
      show(view, frame, candidate, width, generation)
      write("business", next)
    } catch (e: Exception) {
      lastCommit = 0
      runCatching { show(view, before, candidate, width) }
      throw e
    }
    business = next
    lastAction = id
    actions++
    lastEffect = null
    val config = candidate.program?.let(::JSONObject)?.optJSONObject("inputs")
    if (config?.optJSONObject("actions")?.has(id) == true) {
      // No call to this path from preflight, projection refresh, background jobs or undo.
      lastEffect = runCatching {
        check(allowed() && candidate.isCurrent() && summary().revision == candidate.buildId && ui {
          owner === view && generation == mountGeneration && view.coversTarget() && view.displayed == active()
        }) { "LOST_TARGET" }
        check(permitted(JSONObject(requireNotNull(candidate.program)), candidate.buildId)) { "PERMISSION_DENIED" }
        RegionInputs.perform(context, config, id, name)
      }.getOrElse { JSONObject().put("id", id).put("ok", false).put("code", "EFFECT_UNAVAILABLE") }
    }
  }

  private fun status(includeSource: Boolean = false): JSONObject {
    val info = ui {
      val view = owner
      val visible = view?.available() == true
      JSONObject().put("mounted", view != null).put("visible", visible)
        .put("previews", view?.previews ?: 0L)
        .put("surface", view?.surface ?: JSONObject.NULL)
        .put("nodeRecords", view?.nodeRecords ?: 0).put("nodeReplays", view?.nodeReplays ?: 0)
        .put("directNodes", view?.directNodes ?: 0)
        .put("width", view?.dpWidth ?: 0).put("instance", view?.instance ?: 0)
        .put("verified", visible && view?.coversTarget() == true && !view.touching && view.displayed == active() && view.frameAt == lastCommit && lastCommit > 0)
    }
    val scene = rendered
    RegionRecipe.describe(running?.program, info, includeSource)
    info.put("evaluations", renderCount).put("refreshes", refreshCount).put("lastEvalNs", lastEvalNs)
      .put("lastEffect", lastEffect ?: JSONObject.NULL).put("lastChange", lastChange ?: JSONObject.NULL)
    info.put("target", name).put("revision", active()).put("process", Process.myPid())
      .put("active", source(running?.program).isNotEmpty()).put("lastError", lastFailure)
      .put("frameNs", lastCommit).put("events", actions).put("lastEvent", lastAction)
      .put("state", business).put("height", scene?.height ?: 0)
      .put("signature", scene?.signature ?: "")
      .put("texts", JSONArray(scene?.nodes?.filter { it.kind == "text" && !it.sensitive && it.mayPaint(scene.width, scene.height.toFloat()) }?.map { it.text } ?: emptyList<String>()))
      .put("hits", JSONArray().also { hits -> scene?.hits?.forEach { hits.put(JSONObject().put("id", it.id).put("label", it.label).put("gesture", it.gesture)) } })
    info.put("title", summary().title ?: JSONObject.NULL)
    if (includeSource) info.put("source", source(running?.program)).put("memory", memory)
    return info
  }

  fun call(method: String, args: JSONObject, publisher: JSONObject? = null,
    accept: ((JSONObject, () -> Unit) -> Unit)? = null): JSONObject {
    val started = stamp()
    val pending = AtomicBoolean(true)
    val request = worker.submit<JSONObject> {
      check(allowed()) { "RECOVERY_LOCKED" }
      ensureStarted()
      if (method == "status" || method == "read") return@submit status(method == "read")
      if (method == "verify") {
        val current = target()
        if (running?.program != null && !status().getBoolean("verified")) refresh(current)
        return@submit status()
      }
      if (method == "backgroundStatus") return@submit RegionBackground.status(context, name)
      require(method in setOf("apply", "patch", "act", "undo", "probe", "tick", "invoke")) { "UNKNOWN_METHOD" }
      require(args.optString("base") == active()) { "STALE_REVISION" }
      if (method == "invoke") return@submit invoke(args)
      if (method == "tick") return@submit tick { output, commit ->
        check(pending.get()) { "JOB_STOPPED" }
        requireNotNull(accept) { "UNKNOWN_METHOD" }.invoke(output) {
          check(pending.compareAndSet(true, false)) { "JOB_STOPPED" }
          commit()
        }
      }
      val view = target()
      currentSurface = ui { view.surface }
      if (method == "probe") {
        val candidate = requireNotNull(running) { "NO_PROGRAM" }
        val signed = requireNotNull(candidate.program) { "NO_PROGRAM" }
        require(candidate.isCurrent() && source(signed).isNotEmpty()) { "STALE_REVISION" }
        val width = ui { view.dpWidth }
        if (args.has("drag")) {
          val sample = args.getJSONObject("drag")
          val preview = dragScene(signed, width, sample.getString("id"), sample.getDouble("x"), sample.getDouble("y"))
          return@submit status().put("trialOnly", true).put("previewSignature", preview.signature)
            .put("previewTexts", JSONArray(preview.nodes.filter { it.kind == "text" && !it.sensitive &&
              it.mayPaint(preview.width, preview.height.toFloat()) }.map { it.text }))
        }
        val base = evaluate(signed, width, business).scene
        val checks = exercise(signed, base, width, business, args.getJSONArray("tests"))
        return@submit status().put("checks", checks).put("trialOnly", true)
      }
      val tests = JSONArray()
      changing.set(true)
      try {
        val checks = when (method) {
          "act" -> { action(view, args.getString("id")); tests }
          "undo" -> {
            val previous = read("undo").optString(active())
            require(previous.isNotEmpty()) { "NOTHING_TO_UNDO" }
            activate(view, previous, tests, started)
          }
          else -> {
            val previous = if (method == "patch") requireNotNull(running?.program) { "NO_PROGRAM" } else null
            activate(view, RegionRecipe.build(name, args, previous, publisher), args.optJSONArray("tests") ?: tests, started)
          }
        }
        status().put("checks", checks)
      } finally { changing.set(false) }
    }
    return try { request.get(22, TimeUnit.SECONDS) }
    catch (e: ExecutionException) { throw (e.cause ?: e) }
    finally { if (accept != null && pending.getAndSet(false)) request.cancel(false) }
  }
}
