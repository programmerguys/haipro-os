package org.agentos.agent.bridge.genui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.util.Base64
import org.json.JSONObject

/**
 * Process-wide registry of L1 GenUI surfaces (AI card, negative-one-screen module, desktop capsule…),
 * keyed by a JS-chosen surface id. JS commits frames through `TakuAgent.genuiAstCommit`; any mounted
 * [GenUiSurfaceView] with the same id renders them. Frames come from this APK's own verified JS bundle,
 * so the store runs the integrity-only policy (see [GenUiFrameVerifier]).
 */
object GenUiSurfaces {
  const val MAX_SURFACES = 64
  const val MAX_FRAME_BASE64 = 4 * ((GenUiLimits.MAX_FRAME_BYTES + 2) / 3)
  private val SURFACE_ID = Regex("[A-Za-z0-9_.:/-]{1,128}")
  private val stores = LinkedHashMap<String, GenUiAstStore>()

  /** Store for [surfaceId]; at capacity the oldest store no mounted view listens to is dropped first. */
  @Synchronized fun store(surfaceId: String): GenUiAstStore {
    require(SURFACE_ID.matches(surfaceId)) { "bad surface id" }
    stores[surfaceId]?.let { return it }
    if (stores.size >= MAX_SURFACES) {
      val idle = stores.entries.firstOrNull { !it.value.hasListeners }?.key
      require(idle != null) { "too many mounted surfaces" }
      stores.remove(idle)
    }
    return GenUiAstStore().also { stores[surfaceId] = it }
  }

  /** The store for [surfaceId] if one exists; never creates one (the capsule shell asks "is there an L1 frame?"). */
  @Synchronized fun peek(surfaceId: String): GenUiAstStore? = stores[surfaceId]

  /** `{ok, revision, commitUs, decodeUs, applyUs, changes}` or `{ok:false, code, revision}`; never throws. */
  fun commit(surfaceId: String, frameBase64: String): String {
    val store = try { store(surfaceId) } catch (e: IllegalArgumentException) { return error("BAD_SURFACE", 0) }
    // Refuse before decoding: base64 of a maximal frame is 4·⌈256 KiB / 3⌉ chars.
    if (frameBase64.length > MAX_FRAME_BASE64) return error("TOO_LARGE", store.snapshot.revision)
    val bytes = try { Base64.getDecoder().decode(frameBase64) } catch (e: IllegalArgumentException) { return error("BAD_BASE64", store.snapshot.revision) }
    return try {
      val commit = store.commit(bytes)
      JSONObject().put("ok", true).put("revision", commit.snapshot.revision)
        .put("commitUs", commit.commitNanos / 1000.0).put("decodeUs", commit.decodeNanos / 1000.0).put("applyUs", commit.applyNanos / 1000.0)
        .put("changes", commit.diff.changeCount).toString()
    } catch (e: GenUiAstRejected) {
      error(e.code, store.snapshot.revision)
    }
  }

  @Synchronized fun reset(surfaceId: String): String {
    stores[surfaceId]?.reset()
    return JSONObject().put("ok", true).toString()
  }

  @Synchronized fun stats(surfaceId: String): String =
    (stores[surfaceId]?.probe?.toJson() ?: JSONObject()).put("revision", stores[surfaceId]?.snapshot?.revision ?: 0).toString()

  private fun error(code: String, revision: Long) = JSONObject().put("ok", false).put("code", code).put("revision", revision).toString()
}

/**
 * Native host for one surface. Commits arrive on whichever thread called the module (the JS thread);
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
    listener = view.attach(target) { task -> main.postAtTime({ if (renderer === view) task.run() }, token, SystemClock.uptimeMillis()) }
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
