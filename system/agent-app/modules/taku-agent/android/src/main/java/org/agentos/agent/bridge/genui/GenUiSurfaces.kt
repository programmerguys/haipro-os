package org.agentos.agent.bridge.genui

import android.content.Context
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

  /** Store for [surfaceId]; at capacity the oldest store no mounted view listens to is dropped first. */
  @Synchronized fun store(surfaceId: String): GenUiAstStore {
    require(SURFACE_ID.matches(surfaceId)) { "bad surface id" }
    stores[surfaceId]?.let { return it }
    if (stores.size >= MAX_SURFACES) {
      val idle = stores.entries.firstOrNull { !it.value.hasListeners }?.key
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
  private val main = Handler(Looper.getMainLooper())
  private val content = FrameLayout(context)
  private var store: GenUiAstStore? = null
  private var renderer: GenUiNativeRenderer<android.view.View>? = null
  private var listener: GenUiAstStore.Listener? = null
  private var postToken: Any? = null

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
    val target = try { GenUiSurfaces.store(id) } catch (e: IllegalArgumentException) { return }
    val adapter = AndroidGenUiViewAdapter(context, content) { action ->
      onAction(mapOf("nodeId" to action.nodeId, "event" to action.event, "action" to action.action, "params" to GenUiAstCodec.toJsonValue(action.params).toString()))
    }
    val view = GenUiNativeRenderer(adapter, target.probe)
    // Every runnable of this binding carries `token`, so unbind() can drop the ones not yet run.
    val token = Any()
    store = target
    renderer = view
    postToken = token
    // Subscribe and read the start state atomically; events then reach the UI thread in generation
    // order and the renderer drops anything not newer than what it shows.
    listener = view.attach(target) { task -> post(token) { if (renderer === view) task.run() } }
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
    listener?.let { store?.removeListener(it) }
    postToken?.let(main::removeCallbacksAndMessages)
    postToken = null
    listener = null
    store = null
    renderer = null
    content.removeAllViews()
  }
}
