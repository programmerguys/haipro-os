// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import android.content.Context
import android.net.Uri
import android.os.IBinder
import android.os.Looper
import android.os.Process
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime
import org.agentos.agent.bridge.regions.RegionEvaluator
import org.agentos.agent.bridge.regions.RegionPublisher
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Signed behaviour installed at the data owner's boundary. No Activity, UI slot, React reload,
 * JS callback into Android or background polling. Installation and recovery are process scoped.
 */
object SystemPrograms {
  private val threadOrder = AssistantThreadOrder()
  private val assistant = OrderPeer(threadOrder)
  private val islandOrder = IslandOrder()
  private val island = OrderPeer(islandOrder)
  private val threadListeners = CopyOnWriteArraySet<() -> Unit>()
  private val islandChange = Uri.parse("content://org.agentos.agent.systemcode/decisions/" + IslandOrder.TARGET)

  fun watchThreadOrder(listener: () -> Unit): () -> Unit {
    threadListeners.add(listener)
    return { threadListeners.remove(listener) }
  }

  private fun changed(context: Context, target: String) {
    when (target) {
      AssistantThreadOrder.TARGET -> threadListeners.forEach { runCatching { it() } }
      IslandOrder.TARGET -> initializer.execute {
        runCatching { context.contentResolver.notifyChange(islandChange, null, 0) }
      }
    }
  }
  private val owners = mapOf<String, (Context) -> ProgramOwner>(
    "notifications.order" to { NotificationOrder(it) },
    "livedata.resolve" to { DataResolution(it) },
    AssistantThreadOrder.TARGET to { threadOrder },
    IslandOrder.TARGET to { islandOrder },
    SkillHint.TARGET to {
      SkillHint({ BrokerInvocations.listening(SkillHint.TARGET) }) { lost ->
        BrokerInvocations.register(SkillHint.TARGET, lost) { facts ->
          val owner = synchronized(this) { live[SkillHint.TARGET] }
          checkNotNull(owner) { "NO_PROGRAM" }.invoke(facts)
        }
      }
    },
  )
  private val live = mutableMapOf<String, SystemProgram>()
  private var services: LiveServices? = null

  @Synchronized private fun runtime(context: Context): LiveServices {
    check(!closed) { "RECOVERY_LOCKED" }
    return services ?: LiveServices(context.applicationContext).also { services = it }
  }

  fun agyContext(context: Context, facts: JSONObject): JSONObject {
    check(Looper.myLooper() != Looper.getMainLooper()) { "WORKER_REQUIRED" }
    return runtime(context).context(facts)
  }
  private val projections = setOf("livedata.resolve", "notifications.order", "assistant.threadOrder", "systemui.islandOrder")
  private val initializer = Executors.newSingleThreadExecutor { Thread(it, "SystemCodeRestore").apply { isDaemon = true } }
  @Volatile private var closed = false
  private fun root(context: Context) = File(context.noBackupFilesDir, "live-system/v1")
  private var restored: Pair<ProgramClaims, List<String>>? = null

  @Synchronized private fun directory(context: Context) = restored ?:
    ProgramClaims.recover(root(context), owners.keys).also { restored = it }

  private fun key(args: JSONObject): String {
    if (!args.has("targets")) return args.optString("target").also { require(it in owners) { "UNKNOWN_OWNER" } }
    val targets = args.optJSONArray("targets")
    require(!args.has("target") && targets != null && targets.length() in 2..8) { "INVALID_TARGETS" }
    val names = List(targets.length()) { targets.opt(it) as? String ?: error("INVALID_TARGETS") }
    require(names.toSet().size == names.size && projections.containsAll(names)) { "INVALID_TARGETS" }
    return names.sorted().joinToString("+")
  }

  @Synchronized private fun program(context: Context, target: String): SystemProgram {
    check(!closed) { "RECOVERY_LOCKED" }
    return live.getOrPut(target) {
      val app = context.applicationContext
      val claims = directory(app).first
      val owner = if ('+' in target) ProjectionGroup(target.split('+').map {
        require(it in projections) { "INVALID_TARGETS" }
        owners.getValue(it)(app) as AtomicBinding
      }) else owners.getValue(target)(app)
      check(owner.name == target) { "DOMAIN_MISMATCH" }
      SystemProgram(owner, File(root(app), target), RegionEvaluator(app)::evaluate,
        enabled = { !closed && HotBundleRuntime.regionsAllowed() },
        authorized = { RegionPublisher.permitted(app, it) }, claims = claims,
        onOrderChanged = { changed(app, it) })
    }
  }

  internal fun restore(context: Context) {
    initializer.execute {
      if (closed || !HotBundleRuntime.regionsAllowed()) return@execute
      val stored = runCatching { directory(context).second }.getOrElse { return@execute }
      for (target in stored) runCatching { program(context, target).restore() }
    }
  }

  internal fun retire() {
    val previous = synchronized(this) {
      closed = true
      services?.let { runtime ->
        runtime.stop()
        services = null
        initializer.execute { runtime.retire() }
      }
      live.values.toList()
    }
    previous.forEach { runCatching { it.retire() } }
  }

  /** The provider authenticates a distinct caller for each method. Never choose a peer
   * based on the untrusted target in a request. */
  fun invokeOwner(context: Context, token: IBinder, sequence: Long, args: JSONObject, method: String): JSONObject {
    check(Looper.myLooper() != Looper.getMainLooper()) { "WORKER_REQUIRED" }
    val (peer, name) = when (method) {
      "invokeOwner", "withdrawOwner" -> assistant to threadOrder.name
      "invokeIsland", "withdrawIsland" -> island to islandOrder.name
      else -> error("UNKNOWN_OWNER")
    }
    val withdraw = method == "withdrawOwner" || method == "withdrawIsland"
    require(args.opt("target") == name && args.length() == (if (withdraw) 1 else 2)) { "UNKNOWN_OWNER" }
    check(!closed && HotBundleRuntime.regionsAllowed()) { "RECOVERY_LOCKED" }
    val generation = peer.receive(token, sequence, if (withdraw) null else args.getJSONObject("facts"))
    if (withdraw) return JSONObject().put("withdrawn", true)
    val writer = directory(context).first.writerFor(name) ?: error("NO_PROGRAM")
    return program(context, writer).readForOwner(name, generation)
  }

  fun call(context: Context, method: String, args: JSONObject, publisher: JSONObject?): JSONObject {
    check(Looper.myLooper() != Looper.getMainLooper()) { "WORKER_REQUIRED" }
    val result = when (method) {
      "list" -> JSONObject().put("targets", JSONArray(owners.keys))
        .put("servicesMethod", "services").put("runtimeTargets", JSONArray(listOf(LiveBinding.CONTEXT, LiveBinding.ROUTER)))
        .put("linkable", JSONArray(projections))
        .put("recoveryRequired", JSONArray(directory(context).first.unavailable()))
        .put("linked", JSONArray(directory(context).first.linked().map { JSONArray(it.split('+')) }))
        .put("enabled", !closed && HotBundleRuntime.regionsAllowed())
      "guide" -> JSONObject().put("guide", GUIDE)
      "services", "state", "invoke" -> runtime(context).call(method, args, publisher)
      else -> if (!args.has("targets") && LiveBinding.handles(args.optString("target")))
        runtime(context).call(method, args, publisher)
      else program(context, key(args)).call(method, args, publisher)
    }
    return result.put("process", Process.myPid())
  }

  private const val GUIDE = """System behaviour programs. No window is required. Read list, status and snapshot first.
services lists installed logical services. New targets service.<name> (ASCII lower-case initial, then letters, digits, dot, underscore or hyphen). status gives base revision. probe/apply take {target,base,source} as usual. On {kind:"describe"} return {commands:[names],events:[event names]}; on {kind:"command" or "event",name,data,state} return {state:object,view?:string,emit?:{name:"service.topic",data:value}}. Command names use the same alphabet without service. invoke takes {target,name,data}, returns steps and routes. state reads durable state. Failed chains commit no service state. Code undo does not rewind facts.
runtime.dispatch is a replaceable delivery function. Input {sender,event,targets:[eligible service names]}; return {targets:ordered subset}. Empty list suppresses delivery. It cannot add ineligible recipients. agy.context is an isolated per-turn function. Input {prompt,style}, return only {style:"concise" or "detailed"}. No credentials, tools or saved prompts. Confirm actual use via readTaskDetail liveAgyContext on a subsequent eligible main chat request. Explicit settings win.
assistant.threadOrder receives {items:[{id,updatedAt,createdAt,unread,active,main}]} on a real Assistant threads/list read. Return {order:[all numeric ids exactly once]}. Open or query the real list first. No names, IDs or content are available. The provider verifies the prepared order. To verify consumption compare liveOrder.revision and liveOrder.activation from manageAssistant threads/list with the program and check the actual ordered rows. No receipt means unconfirmed.
agy.skillHint runs per eligible main chat turn. The function receives {prompt,skills:[enabled names],builtin:name or null} and must return {skill:name from skills or null}, including {skill:null} for an empty list. Explicit user selections bypass it. Use probe with your own facts to test examples. No prompts are retained here. ready means the function can take calls, evaluations counts successful computations. Confirm actual use from the broker task's runtime-info.json skillHint origin and revision. The provider cannot attest consumption.
For linked decisions, give targets:[two or more linkable names] instead of target. One function receives and returns objects keyed by every target. Use the same set for all calls. Include the current status activation and base revision on probe, apply, reset and undo. A group has one signed version, undo and fault boundary. OWNER_IN_USE means an overlapping program owns the target. Read list and do not displace existing work.
For a single program apply or probe {target,base:exact revision,source:JS function expression}. The function receives the facts from snapshot. Pure, synchronous, no UI, events or Android calls. probe never installs a program. notifications.order returns {order:[all current numeric ids in the desired order]}; livedata.resolve returns {choices:{topic:"app" or "broker"}} for current conflicts only. read gives source and current verified output. verify rereads real owner facts. reset returns to built-in code. undo restores the previous signed version. Both require target and base. INPUT_CHANGED means inspect a fresh snapshot. PENDING_CHECK_STATUS means read status before retrying. A receipt on an empty input cannot establish a changed user-visible result."""
}
