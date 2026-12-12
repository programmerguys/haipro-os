package org.agentos.agent.bridge.genui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.view.MotionEvent
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.util.Base64
import java.security.MessageDigest
import org.json.JSONArray
import org.agentos.agent.bridge.hotbundle.TrustAnchors
import org.json.JSONObject

/**
 * Process-wide registry of L1 GenUI surfaces (AI card, negative-one-screen module, desktop capsule…),
 * keyed by a surface id. Two lanes feed the same stores:
 *
 * - **JS lane** — `TakuAgent.genuiAstCommit` (base64, legacy) and `genuiAstCommitBytes` (Uint8Array →
 *   ByteArray, no base64). Frames come from this APK's own verified JS bundle, so they run the
 *   integrity policy (see [GenUiFrameVerifier]).
 * - **Direct lane** — [commitDirectBytes]: native producers (broker push, remote node, system service)
 *   hand raw `haipro.genui-ast/1` bytes straight to the store on their own thread. No JS thread, no
 *   base64, and an Ed25519 signature from the caller's trust anchors is mandatory.
 *
 * A surface has one writer lane at a time ([GenUiOrigin]): the first *successful* commit claims it, the
 * other lane is refused with `WRONG_ORIGIN` until [reset]. Otherwise a JS bridge and a native producer
 * would each see the other's revisions as STALE_BASE and ping-pong full snapshots; and a refused
 * (forged) direct frame can never take a JS surface away.
 */
object GenUiSurfaces {
  const val MAX_SURFACES = 64
  const val MAX_FRAME_BASE64 = 4 * ((GenUiLimits.MAX_FRAME_BYTES + 2) / 3)
  private val SURFACE_ID = Regex("[A-Za-z0-9_.:/-]{1,128}")
  private val stores = LinkedHashMap<String, GenUiAstStore>()
  private val owners = HashMap<String, GenUiOrigin>()

  // A reserved namespace prevents an unleased JS producer (including an old runtime being torn
  // down) from replacing or resetting a managed surface. The lane guard alone only separates JS
  // from direct ingress, not two producers on the same lane.
  private val leases = HashMap<String, Writer>()
  private class Writer(val owner: Any, val token: String, val bindingId: String, val mountEpoch: Long) {
    var renderRev = -1L
    var generation = -1L
    var proof: Evidence? = null
  }

  // No JS receipt setter. Only native view events carrying the installed lease and binding can update this record.
  // The short, in-memory history lets a reader see a click even when it navigates away or immediately redraws.
  private val history = ArrayDeque<Evidence>()
  private val taskSurface = Regex("livecap/task/[0-9]{1,16}")
  private val taskBinding = Regex("t-[0-9a-f]{64}(:[0-9a-f]{64})?")
  private fun digest(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    val digits = "0123456789abcdef"
    return buildString(64) {
      for (b in bytes) {
        append(digits[(b.toInt() ushr 4) and 15])
        append(digits[b.toInt() and 15])
      }
    }
  }

  private data class Evidence(
    val surfaceId: String, val bindingId: String, val mountEpoch: Long, val renderRev: Long, val viewToken: Any?,
    val boundAtNs: Long, val drawnAtNs: Long? = null, val actionAtNs: Long? = null,
    val actionSha256: String? = null, val actionCount: Long = 0,
  ) {
    fun json(): JSONObject {
      val phase = when {
        viewToken == null -> "unbound"
        actionAtNs != null -> "action"
        drawnAtNs != null -> "drawn"
        else -> "bound"
      }
      // Only stable machine-generated ids may be exposed verbatim, even to a trusted reader.
      return JSONObject().put("surfaceId", if (taskSurface.matches(surfaceId)) surfaceId else "sha256:" + digest(surfaceId))
        .put("bindingId", if (taskBinding.matches(bindingId)) bindingId else "sha256:" + digest(bindingId))
        .put("mountEpoch", mountEpoch).put("renderRev", renderRev)
        .put("active", viewToken != null).put("unbound", viewToken == null).put("phase", phase)
        .put("boundAtNs", boundAtNs).put("drawnAtNs", drawnAtNs ?: JSONObject.NULL)
        .put("actionAtNs", actionAtNs ?: JSONObject.NULL).put("actionCount", actionCount)
        .put("actionSha256", actionSha256 ?: JSONObject.NULL).put("present", JSONObject.NULL)
    }
  }

  /** Registry lock only. Never take a store lock while an evidence reader holds the registry lock. */
  private fun retire(w: Writer) {
    val proof = w.proof ?: return
    if (history.size >= 32) history.removeFirst()
    history.addLast(proof.copy(viewToken = null))
    w.proof = null
  }

  private fun activeWriter(t: Target): Writer? = leases[t.surfaceId]?.takeIf {
    it.token == t.leaseId && it.bindingId == t.bindingId && it.mountEpoch == t.mountEpoch &&
      it.renderRev == t.renderRev && it.generation >= 0
  }

  @Synchronized internal fun bound(t: Target, token: Any, ns: Long): Boolean {
    val w = activeWriter(t) ?: return false
    if (w.proof?.viewToken === token) return true
    retire(w)
    w.proof = Evidence(t.surfaceId, t.bindingId, t.mountEpoch, t.renderRev, token, ns)
    return true
  }

  @Synchronized internal fun drawn(t: Target, token: Any, ns: Long): Boolean {
    val w = activeWriter(t) ?: return false
    val proof = w.proof?.takeIf { it.viewToken === token && ns >= it.boundAtNs } ?: return false
    if (proof.drawnAtNs == null) w.proof = proof.copy(drawnAtNs = ns)
    return true
  }

  internal fun actionDispatched(t: Target, token: Any, action: GenUiAction, ns: Long): Boolean {
    // Never retain the payload, arguments, node name or any visible content.
    val sha = digest(action.event + "|" + action.action + "|" + action.nodeId)
    return synchronized(this) {
      val w = activeWriter(t) ?: return@synchronized false
      val proof = w.proof ?: return@synchronized false
      val drawn = proof.drawnAtNs ?: return@synchronized false
      if (proof.viewToken !== token || ns < (proof.actionAtNs ?: drawn)) return@synchronized false
      w.proof = proof.copy(actionAtNs = ns, actionSha256 = sha, actionCount = proof.actionCount + 1)
      true
    }
  }

  @Synchronized internal fun detached(t: Target, token: Any) {
    val w = activeWriter(t) ?: return
    if (w.proof?.viewToken === token) retire(w)
  }

  /** Read-only diagnostics. A native draw is neither presentation nor a successful business operation. */
  fun targetEvidence(): JSONObject {
    val rows = synchronized(this) { leases.values.mapNotNull { it.proof }.sortedByDescending { it.boundAtNs } + history.reversed() }
    val array = JSONArray()
    for (row in rows) array.put(row.json())
    return JSONObject().put("schema", "haipro.live-targets/1").put("clock", "elapsedRealtimeNanos").put("targets", array)
  }

  internal data class Target(val surfaceId: String, val leaseId: String, val bindingId: String, val mountEpoch: Long, val renderRev: Long) {
    fun event(): Map<String, Any> = mapOf(
      "surfaceId" to surfaceId, "leaseId" to leaseId, "bindingId" to bindingId,
      "mountEpoch" to mountEpoch.toDouble(), "renderRev" to renderRev.toDouble(),
    )
  }

  internal fun managed(surfaceId: String): Boolean = surfaceId.startsWith("livecap/")
  private fun counter(value: Double): Boolean = value in 0.0..9007199254740991.0 && value == value.toLong().toDouble()

  @Synchronized internal fun acquire(owner: Any, surfaceId: String, bindingId: String, epoch: Double): String {
    if (!managed(surfaceId) || !SURFACE_ID.matches(surfaceId) || bindingId.isBlank() || bindingId.length > 256 || !counter(epoch)) {
      return error("BAD_TARGET", 0)
    }
    if (leases.containsKey(surfaceId)) return error("LEASE_BUSY", 0)
    val store = try { store(surfaceId) } catch (_: IllegalArgumentException) { return error("SURFACE_LIMIT", 0) }
    val writer = Writer(owner, java.util.UUID.randomUUID().toString(), bindingId, epoch.toLong())
    leases[surfaceId] = writer
    return JSONObject().put("ok", true).put("leaseId", writer.token).put("revision", store.snapshot.revision).toString()
  }

  @Synchronized private fun writer(surfaceId: String, store: GenUiAstStore, token: String): Writer? =
    leases[surfaceId]?.takeIf { it.token == token && stores[surfaceId] === store }

  // Lock ordering: a store's monitor precedes registry access. Never wait for this monitor while
  // holding the registry. Native view callbacks also take this monitor to pair a generation with
  // its exact immutable binding rather than whichever revision mounted most recently.
  internal fun managedCommit(owner: Any, id: String, token: String, renderRev: Double, bytes: ByteArray): String {
    val store = peek(id) ?: return error("STALE_TARGET", 0)
    synchronized(store) {
      val w = writer(id, store, token)?.takeIf { it.owner === owner } ?: return error("STALE_TARGET", store.snapshot.revision)
      if (!counter(renderRev) || renderRev.toLong() <= w.renderRev) return error("STALE_TARGET", store.snapshot.revision)
      if (bytes.size > GenUiLimits.MAX_FRAME_BYTES) return error("TOO_LARGE", store.snapshot.revision)
      return try {
        val result = store.commit(bytes, GenUiFrameVerifier.IN_PROCESS, monotonic = true)
        synchronized(this) {
          retire(w)
          w.renderRev = renderRev.toLong()
          w.generation = result.generation
        }
        claim(id, store, GenUiOrigin.JS)
        GenUiDirectResult.accepted(result).toJson()
      } catch (e: GenUiAstRejected) {
        error(e.code, store.snapshot.revision)
      }
    }
  }

  internal fun target(id: String, store: GenUiAstStore, token: String, generation: Long): Target? = synchronized(store) {
    val w = writer(id, store, token) ?: return@synchronized null
    if (generation < 0 || w.generation != generation || store.generation != generation || store.snapshot.rootId == null) null
    else Target(id, token, w.bindingId, w.mountEpoch, w.renderRev)
  }

  internal fun managedReset(owner: Any, id: String, token: String, release: Boolean): String {
    val store = peek(id) ?: return error("STALE_TARGET", 0)
    synchronized(store) {
      val w = writer(id, store, token)?.takeIf { it.owner === owner } ?: return error("STALE_TARGET", store.snapshot.revision)
      synchronized(this) {
        retire(w)
        w.generation = -1 // do not reopen older renderRev numbers on a retained lease
      }
      store.reset()
      synchronized(this) {
        owners.remove(id)
        if (release) leases.remove(id)
      }
      return JSONObject().put("ok", true).toString()
    }
  }

  internal fun releaseAll(owner: Any) {
    val owned = synchronized(this) { leases.filterValues { it.owner === owner }.mapValues { it.value.token } }
    for ((id, token) in owned) managedReset(owner, id, token, release = true)
  }

  /** Store for [surfaceId]; at capacity the oldest store no mounted view listens to is dropped first. */
  @Synchronized fun store(surfaceId: String): GenUiAstStore {
    require(SURFACE_ID.matches(surfaceId)) { "bad surface id" }
    stores[surfaceId]?.let { return it }
    if (stores.size >= MAX_SURFACES) {
      val idle = stores.entries.firstOrNull { !it.value.hasListeners && it.key !in leases }?.key
      require(idle != null) { "too many mounted surfaces" }
      stores.remove(idle)
      owners.remove(idle)
    }
    return GenUiAstStore().also { stores[surfaceId] = it }
  }

  /** The store for [surfaceId] if one exists; never creates one (the capsule shell asks "is there an L1 frame?"). */
  @Synchronized fun peek(surfaceId: String): GenUiAstStore? = stores[surfaceId]

  /** Which lane writes [surfaceId], or null while nobody has committed since the last reset. */
  @Synchronized fun owner(surfaceId: String): GenUiOrigin? = owners[surfaceId]

  @Synchronized private fun claimable(surfaceId: String, store: GenUiAstStore, origin: GenUiOrigin): Boolean =
    stores[surfaceId] === store && (owners[surfaceId] ?: origin) == origin

  @Synchronized private fun claim(surfaceId: String, store: GenUiAstStore, origin: GenUiOrigin) {
    if (stores[surfaceId] === store) owners.putIfAbsent(surfaceId, origin)
  }

  /** JS lane, legacy entry: `{ok, revision, commitUs, decodeUs, applyUs, changes}` or `{ok:false, code, revision}`; never throws. */
  fun commit(surfaceId: String, frameBase64: String): String {
    if (managed(surfaceId)) return error("LEASE_REQUIRED", 0)
    val store = try { store(surfaceId) } catch (e: IllegalArgumentException) { return error("BAD_SURFACE", 0) }
    // Refuse before decoding: base64 of a maximal frame is 4·⌈256 KiB / 3⌉ chars.
    if (frameBase64.length > MAX_FRAME_BASE64) return error("TOO_LARGE", store.snapshot.revision)
    val bytes = try { Base64.getDecoder().decode(frameBase64) } catch (e: IllegalArgumentException) { return error("BAD_BASE64", store.snapshot.revision) }
    return commitOn(surfaceId, store, bytes, GenUiOrigin.JS, GenUiFrameVerifier.INTEGRITY_ONLY).toJson()
  }

  /**
   * JS lane, binary entry (`genuiAstCommitBytes`): the JSI layer copies the Uint8Array into [frame] once,
   * no base64 either side. Same trust domain as the bundle, so a frame without the SHA-256 trailer is
   * accepted ([GenUiFrameVerifier.IN_PROCESS]); a trailer or signature that is present is still checked.
   */
  fun commitBytes(surfaceId: String, frame: ByteArray): String {
    if (managed(surfaceId)) return error("LEASE_REQUIRED", 0)
    val store = try { store(surfaceId) } catch (e: IllegalArgumentException) { return error("BAD_SURFACE", 0) }
    return commitOn(surfaceId, store, frame, GenUiOrigin.JS, GenUiFrameVerifier.IN_PROCESS).toJson()
  }

  /**
   * Direct lane: native-origin frame bytes → Ed25519 verify against [trustAnchors] → decode → store →
   * mounted [GenUiSurfaceView]s get the diff posted to the UI thread. Runs on the caller's thread and
   * never touches the JS runtime. Empty [trustAnchors] refuse everything (`NO_TRUST_ANCHORS`): an
   * external frame is never accepted on integrity alone. Never throws.
   */
  fun commitDirectBytes(surfaceId: String, frameBytes: ByteArray, trustAnchors: TrustAnchors): GenUiDirectResult {
    if (managed(surfaceId)) return GenUiDirectResult.refused("LEASE_REQUIRED", 0)
    val store = try { store(surfaceId) } catch (e: IllegalArgumentException) { return GenUiDirectResult.refused("BAD_SURFACE", 0) }
    if (trustAnchors.size == 0) return GenUiDirectResult.refused("NO_TRUST_ANCHORS", store.snapshot.revision).also { store.probe.recordRejected(it.code!!) }
    return commitOn(surfaceId, store, frameBytes, GenUiOrigin.DIRECT, GenUiFrameVerifier.signed(trustAnchors))
  }

  // Ownership check, commit and claim are one step per surface (the store is the lock), so two lanes
  // racing on an unowned surface cannot both win; other surfaces are not serialized behind it.
  private fun commitOn(surfaceId: String, store: GenUiAstStore, bytes: ByteArray, origin: GenUiOrigin, policy: GenUiFrameVerifier): GenUiDirectResult {
    if (bytes.size > GenUiLimits.MAX_FRAME_BYTES) return GenUiDirectResult.refused("TOO_LARGE", store.snapshot.revision)
    synchronized(store) {
      if (!claimable(surfaceId, store, origin)) return GenUiDirectResult.refused("WRONG_ORIGIN", store.snapshot.revision)
      return try {
        val commit = store.commit(bytes, policy)
        claim(surfaceId, store, origin)
        GenUiDirectResult.accepted(commit)
      } catch (e: GenUiAstRejected) {
        GenUiDirectResult.refused(e.code, store.snapshot.revision)
      }
    }
  }

  /** Drops the tree and releases the writer lane, so either lane may claim the surface again. */
  @Synchronized fun reset(surfaceId: String): String {
    if (managed(surfaceId)) return error("LEASE_REQUIRED", 0)
    stores[surfaceId]?.reset()
    owners.remove(surfaceId)
    return JSONObject().put("ok", true).toString()
  }

  @Synchronized fun stats(surfaceId: String): String =
    (stores[surfaceId]?.probe?.toJson() ?: JSONObject()).put("revision", stores[surfaceId]?.snapshot?.revision ?: 0)
      .put("origin", owners[surfaceId]?.wire ?: JSONObject.NULL).toString()

  private fun error(code: String, revision: Long) = GenUiDirectResult.refused(code, revision).toJson()
}

/** Writer lane of a surface; see [GenUiSurfaces]. */
enum class GenUiOrigin(val wire: String) { JS("js"), DIRECT("direct") }

/** Outcome of one commit on either lane; [toJson] is the JS module's wire shape. */
class GenUiDirectResult private constructor(val ok: Boolean, val code: String?, val revision: Long, val commit: GenUiCommit?) {
  fun toJson(): String {
    val json = JSONObject().put("ok", ok).put("revision", revision)
    if (commit == null) return json.put("code", code).toString()
    return json.put("commitUs", commit.commitNanos / 1000.0).put("decodeUs", commit.decodeNanos / 1000.0)
      .put("applyUs", commit.applyNanos / 1000.0).put("changes", commit.diff.changeCount).toString()
  }

  companion object {
    fun accepted(commit: GenUiCommit) = GenUiDirectResult(true, null, commit.snapshot.revision, commit)
    fun refused(code: String, revision: Long) = GenUiDirectResult(false, code, revision, null)
  }
}

/**
 * Native host for one surface. Commits arrive on whichever thread committed (the JS thread, or a native
 * producer's thread on the direct lane);
 * the listener only posts the immutable snapshot + diff to the UI thread, where [GenUiNativeRenderer]
 * updates the affected Views in place. Uses Android layout because its children are not React views.
 */
class GenUiSurfaceView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout: Boolean = true

  private val onAction by EventDispatcher()
  private val onReceipt by EventDispatcher()
  private val visibleArea = Rect()
  private var drawnGeneration = -1L
  private var boundGeneration = -1L
  private var activeTouch: Long? = null
  private var touchSerial = 0L
  private val main = Handler(Looper.getMainLooper())
  private val content = FrameLayout(context)
  private var store: GenUiAstStore? = null
  private var renderer: GenUiNativeRenderer<android.view.View>? = null
  private var listener: GenUiAstStore.Listener? = null
  private var postToken: Any? = null
  private var proofTarget: GenUiSurfaces.Target? = null

  var writerLease: String? = null
    set(value) {
      if (field == value) return
      field = value
      if (isAttachedToWindow) { unbind(); bind() }
    }

  var surfaceId: String? = null
    set(value) {
      if (field == value) return
      field = value
      if (isAttachedToWindow) { unbind(); bind() }
    }

  init {
    addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    bind()
  }

  override fun onDetachedFromWindow() {
    unbind()
    super.onDetachedFromWindow()
  }

  private fun bind() {
    val id = surfaceId ?: return
    val managed = GenUiSurfaces.managed(id)
    val lease = writerLease
    if (managed && lease == null) return
    val target = try { GenUiSurfaces.store(id) } catch (e: IllegalArgumentException) { return }
    val token = Any()
    val adapter = AndroidGenUiViewAdapter(context, content) { action ->
      if (postToken !== token) return@AndroidGenUiViewAdapter
      val payload = mapOf("nodeId" to action.nodeId, "event" to action.event, "action" to action.action,
        "params" to GenUiAstCodec.toJsonValue(action.params).toString())
      if (managed) {
        val generation = renderer?.generation ?: return@AndroidGenUiViewAdapter
        val stamp = GenUiSurfaces.target(id, target, lease!!, generation) ?: return@AndroidGenUiViewAdapter
        if (!isAttachedToWindow || !isShown || drawnGeneration != generation ||
          (activeTouch != null && activeTouch != generation)) return@AndroidGenUiViewAdapter
        if (stamp != proofTarget) return@AndroidGenUiViewAdapter
        onAction(payload + stamp.event())
        GenUiSurfaces.actionDispatched(stamp, token, action, SystemClock.elapsedRealtimeNanos())
      } else onAction(payload)
    }
    val view = GenUiNativeRenderer(adapter, target.probe)
    // Every runnable of this binding carries `token`, so unbind() can drop the ones not yet run.
    store = target
    renderer = view
    postToken = token
    // Subscribe and read the start state atomically; events then reach the UI thread in generation
    // order and the renderer drops anything not newer than what it shows.
    listener = view.attach(target) { task ->
      post(token) {
        if (renderer !== view) return@post
        if (!managed) { task.run(); return@post }
        try {
          task.run()
        } catch (_: RuntimeException) {
          // Keep the failure local to this region. Never acknowledge a half-applied view tree.
          val stamp = GenUiSurfaces.target(id, target, lease!!, view.generation)
          content.removeAllViews()
          unbind()
          if (stamp != null) onReceipt(stamp.event() + mapOf("phase" to "error", "code" to "MOUNT_FAILED"))
          return@post
        }
        if (view.generation == boundGeneration) return@post
        val stamp = GenUiSurfaces.target(id, target, lease!!, view.generation)
        if (stamp == null) {
          // This event may precede a newer frame in the UI queue. Never let an old view render
          // a different lease's contents, even if React hasn't detached that view yet.
          if (view.generation == target.generation && target.snapshot.rootId != null) unbind()
          return@post
        }
        if (!GenUiSurfaces.bound(stamp, token, SystemClock.elapsedRealtimeNanos())) return@post
        proofTarget = stamp
        boundGeneration = view.generation
        onReceipt(stamp.event() + ("phase" to "bound"))
        invalidate()
      }
    }
  }

  override fun dispatchDraw(canvas: Canvas) {
    super.dispatchDraw(canvas)
    val lease = writerLease ?: return
    val generation = renderer?.generation ?: return
    if (generation != boundGeneration || generation == drawnGeneration || !isShown || windowVisibility != VISIBLE ||
      content.childCount == 0 || !content.getGlobalVisibleRect(visibleArea)) return
    val stamp = GenUiSurfaces.target(surfaceId ?: return, store ?: return, lease, generation) ?: return
    if (stamp != proofTarget || !GenUiSurfaces.drawn(stamp, postToken ?: return, SystemClock.elapsedRealtimeNanos())) return
    drawnGeneration = generation
    // Drawing a nonempty target is still not SurfaceFlinger presentation or a successful action.
    onReceipt(stamp.event() + ("phase" to "drawn"))
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    if (writerLease == null) return super.dispatchTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      touchSerial++
      activeTouch = drawnGeneration
    }
    val handled = super.dispatchTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
      // Android can post performClick instead of invoking it synchronously.
      val serial = touchSerial
      main.post { if (serial == touchSerial) activeTouch = null }
    }
    return handled
  }

  /**
   * Asynchronous message: when a commit lands while a frame's traversal is pending (sync barrier up),
   * a plain post waits behind the barrier and shows one vsync late; an async message runs first, so
   * the View update joins the traversal already scheduled. FIFO among our own messages is kept.
   */
  private fun post(token: Any, block: () -> Unit) {
    val message = Message.obtain(main, Runnable(block))
    message.obj = token
    message.isAsynchronous = true
    main.sendMessageAtTime(message, SystemClock.uptimeMillis())
  }

  private fun unbind() {
    val proof = proofTarget
    if (proof != null) postToken?.let { GenUiSurfaces.detached(proof, it) }
    proofTarget = null
    listener?.let { store?.removeListener(it) }
    postToken?.let(main::removeCallbacksAndMessages)
    postToken = null
    listener = null
    store = null
    renderer = null
    content.removeAllViews()
    boundGeneration = -1
    drawnGeneration = -1
    activeTouch = null
    touchSerial++
  }
}
