package org.agentos.agent.bridge.surface

/** One embedded `MinusOneFeed` surface: the Android side wraps a SurfaceControlViewHost. */
interface EmbeddedSurface {
  /** Opaque `SurfaceControlViewHost.SurfacePackage` handed to the client. */
  val surfacePackage: Any
  fun resize(widthPx: Int, heightPx: Int)
  /**
   * Bottom padding of the embedded root: the keyboard's overlap minus the navigation bar the chat
   * already clears ([Viewport.rootPaddingPx]; Home uses adjustNothing).
   */
  fun setImeInset(bottomPx: Int)
  /** Off-screen: stop drawing (the root view goes invisible, so its window produces no frames). */
  fun setDormant(dormant: Boolean)
  /**
   * The keyboard closed on Home's side, or Home refused it: blur the focused field and detach the
   * keyboard from it ([EmbeddedFieldRelease]). A field that is blurred while the IME stays bound to it
   * takes committed text but no key events, so Backspace silently does nothing.
   */
  fun clearInputFocus()
  /**
   * A `ReactHost.reload` is about to run: detach the React surface from the host so the reload does
   * not restart it in place, but keep the window and its last frame on screen until [release].
   */
  fun stopForReload()
  fun release()
}

/** Builds embedded surfaces on the one hot React host; never creates a host of its own. */
fun interface EmbeddedSurfaceFactory {
  /**
   * Returns null when the app has no React host yet. [onImeRequest] fires when a text field inside
   * the surface gains (show = true) or loses (false) focus; `windowFocused` says whether the embedded
   * window itself holds window focus at that moment (see [Client.onImeRequest]).
   */
  fun create(displayId: Int, hostToken: Any?, viewport: Viewport, onImeRequest: (show: Boolean, windowFocused: Boolean) -> Unit): EmbeddedSurface?
}

/**
 * Hot-core side of the -1 page: serves `TakuSurfaceBroker` sessions, one per client binder.
 *
 * Every surface is a `ReactSurface("MinusOneFeed")` of the single application ReactHost, so the
 * contract's "one host, many surfaces" rule holds: the broker adds a surface, not a runtime. All
 * calls arrive on the main thread (the service re-posts its one-way Binder calls). Nothing here may
 * throw back into the caller: a broken surface is released and reported as an error code.
 */
class MinusOneSurfaceProvider(
  private val factory: EmbeddedSurfaceFactory,
  private val sdkInt: Int,
  private val maxSessions: Int = 2,
  /**
   * Whether any session is on screen changed (the five-shell pool's visibility for Shell 1). Fires on
   * the transition only, never per swipe frame.
   */
  private val onAnyVisible: (Boolean) -> Unit = {},
  /**
   * A client has no session any more (detached, died, evicted, failed attach, broken surface).
   * The service drops its per-client bookkeeping here. Not called for the internal release of a
   * re-attach, and not called when a rejected re-attach leaves the client's old session running.
   */
  private val onClientGone: (Any) -> Unit = {},
) {
  interface Client {
    /** Identity of the caller (its client binder). */
    val key: Any
    fun onSurface(surfacePackage: Any, sessionId: Long)
    fun onError(code: Int)
    /**
     * A field gained ([show]) or lost focus. [windowFocused]: the embedded window already holds window
     * focus, so Home's screen is in front even though Home's own window reports no focus.
     */
    fun onImeRequest(show: Boolean, windowFocused: Boolean)
  }

  /**
   * [surface] is null while a hot cut left the session suspended (detached from the host).
   * [stoppedForReload]: [surface] still shows its last frame but no longer runs; [remountAfterReload]
   * replaces it.
   */
  private class Session(val id: Long, val client: Client, var surface: EmbeddedSurface?, var viewport: Viewport, var dormant: Boolean) {
    var stoppedForReload = false
  }

  private val sessions = LinkedHashMap<Any, Session>()
  private var nextId = 0L

  val sessionCount: Int get() = sessions.size
  /** Some session is on screen (not dormant). */
  val anyVisible: Boolean get() = sessions.values.any { !it.dormant }
  /** Sessions a hot cut suspended; they get a fresh surface on [remountSuspended]. */
  val suspendedCount: Int get() = sessions.values.count { it.surface == null }
  /** Sessions whose surface was stopped for a reload; they get a fresh surface on [remountAfterReload]. */
  val stoppedForReloadCount: Int get() = sessions.values.count { it.stoppedForReload }
  private var lastAnyVisible = false
  private var lastHostToken: Any? = null
  private var lastDisplayId = 0
  fun isDormant(key: Any): Boolean? = sessions[key]?.dormant
  fun sessionId(key: Any): Long? = sessions[key]?.id

  fun attach(client: Client, hostToken: Any?, displayId: Int, viewport: Viewport, version: Int) {
    if (version != SurfaceBrokerWire.VERSION) return reject(client, SurfaceBrokerWire.ERR_VERSION_MISMATCH)
    if (sdkInt < SurfaceBrokerWire.MIN_SDK) return reject(client, SurfaceBrokerWire.ERR_UNSUPPORTED_SDK)
    if (!viewport.valid) return reject(client, SurfaceBrokerWire.ERR_BAD_VIEWPORT)
    // A re-attach from the same client replaces its old surface; it never stacks a second one.
    release(client.key)
    while (sessions.size >= maxSessions) {
      val oldest = sessions.keys.first()
      val evicted = sessions.remove(oldest) ?: break
      quietly { evicted.surface?.release() }
      quietly { evicted.client.onError(SurfaceBrokerWire.ERR_EVICTED) }
      gone(oldest)
    }
    lastHostToken = hostToken
    lastDisplayId = displayId
    val surface = try {
      factory.create(displayId, hostToken, viewport) { show, focused -> sessions[client.key]?.let { quietly { it.client.onImeRequest(show, focused) } } }
    } catch (e: Exception) {
      return reject(client, SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED)
    } ?: return reject(client, SurfaceBrokerWire.ERR_NO_REACT_HOST)
    val session = Session(++nextId, client, surface, viewport, dormant = false)
    sessions[client.key] = session
    try {
      client.onSurface(surface.surfacePackage, session.id)
    } catch (e: Exception) {
      // The client died between attach and reply: do not keep a surface nobody can show.
      release(client.key)
      gone(client.key)
    }
    visibilityChanged()
  }

  fun updateViewport(key: Any, viewport: Viewport) {
    val session = sessions[key] ?: return
    if (!viewport.valid || viewport == session.viewport) return
    val old = session.viewport
    session.viewport = viewport
    val surface = session.surface ?: return
    // The navigation bar reaches the chat as an initial prop: a new bar height (gesture ↔ buttons,
    // rotation) gets a fresh surface built for it, so the chat's inset and the root padding never disagree.
    if (old.navBottomPx != viewport.navBottomPx) {
      if (!session.stoppedForReload) replaceSurface(key, session, surface)
      visibilityChanged()
      return
    }
    if (old.widthPx != viewport.widthPx || old.heightPx != viewport.heightPx) guard(key) { surface.resize(viewport.widthPx, viewport.heightPx) }
    if (old.rootPaddingPx != viewport.rootPaddingPx) guard(key) { surface.setImeInset(viewport.rootPaddingPx) }
  }

  /** Dormant = hidden or progress 0: the surface stops drawing until it is shown again. */
  fun setVisibility(key: Any, visible: Boolean, progress: Float) {
    val session = sessions[key] ?: return
    val dormant = !visible || progress.isNaN() || progress <= 0f
    if (dormant == session.dormant) return
    session.dormant = dormant
    session.surface?.let { surface -> guard(key) { surface.setDormant(dormant) } }
    visibilityChanged()
  }

  fun imeState(key: Any, shown: Boolean) {
    val session = sessions[key] ?: return
    val surface = session.surface ?: return
    if (!shown) guard(key) { surface.clearInputFocus() }
  }

  fun detach(key: Any) { release(key); gone(key) }

  /** The client's binder died (Home crashed or was killed): free its surface. */
  fun clientDied(key: Any) { release(key); gone(key) }

  fun releaseAll() {
    val all = sessions.values.toList()
    sessions.clear()
    all.forEach { quietly { it.surface?.release() } }
    visibilityChanged()
  }

  /**
   * A hot cut starts while the -1 page is off screen: release every surface (so the host's reload does
   * not restart it) but keep the sessions and their clients. The client keeps showing its last frame
   * behind its placeholder until [remountSuspended].
   */
  fun suspendForCut() {
    for (session in sessions.values) {
      val surface = session.surface ?: continue
      session.surface = null
      session.stoppedForReload = false
      quietly { surface.release() }
    }
  }

  /**
   * Main thread, right before every `ReactHost.reload` (hot cut, rollback, APK fallback): each live
   * surface is detached from the host and keeps its last frame. Left attached, the reload would restart
   * the same `ReactSurface` in place inside its SurfaceControlViewHost window, which runs the new JS but
   * draws nothing (the -1 page went blank after a hot cut until a cold start). Suspended sessions
   * (no surface) are left to [remountSuspended].
   */
  fun stopForReload() {
    for ((key, session) in sessions.entries.toList()) {
      val surface = session.surface ?: continue
      if (session.stoppedForReload) continue
      session.stoppedForReload = true
      guard(key) { surface.stopForReload() }
    }
  }

  /**
   * Main thread, once the reload settled: every session stopped by [stopForReload] gets a brand-new
   * `MinusOneFeed` surface and window on the host's current runtime, sent to its client under the same
   * session id (Home swaps the package), and only then is the old one released, so the page goes from
   * the old frame to the new one without a blank in between. A surface that cannot be built is reported
   * to its client, which reconnects with backoff. Never throws: there is nobody to catch it.
   */
  fun remountAfterReload() {
    for ((key, session) in sessions.entries.toList()) {
      if (!session.stoppedForReload) continue
      session.stoppedForReload = false
      val old = session.surface ?: continue
      replaceSurface(key, session, old)
    }
    visibilityChanged()
  }

  /**
   * Builds a fresh surface for [session] from its current viewport and sends it under the same session
   * id (Home swaps the package); only then is [old] released, so the page never blanks in between. A
   * surface that cannot be built is reported to the client, which reconnects with backoff.
   */
  private fun replaceSurface(key: Any, session: Session, old: EmbeddedSurface) {
    val fresh = try {
      factory.create(lastDisplayId, lastHostToken, session.viewport) { show, focused -> sessions[key]?.let { quietly { it.client.onImeRequest(show, focused) } } }
    } catch (e: Exception) { null }
    if (fresh == null) {
      sessions.remove(key)
      quietly { old.release() }
      quietly { session.client.onError(SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED) }
      gone(key)
      return
    }
    session.surface = fresh
    if (session.dormant) quietly { fresh.setDormant(true) }
    try {
      session.client.onSurface(fresh.surfacePackage, session.id)
    } catch (e: Exception) {
      release(key)
      gone(key)
    }
    quietly { old.release() }
  }

  /**
   * The page is shown again after a cut: every suspended session gets a fresh `MinusOneFeed` surface on
   * the current bundle, sent to its client like a re-attach (same session id). A session whose surface
   * cannot be created is reported to its client, which reconnects with backoff. Throws when any surface
   * failed, so the pool counts the fault.
   */
  fun remountSuspended() {
    var failed: Exception? = null
    for ((key, session) in sessions.entries.toList()) {
      if (session.surface != null) continue
      val surface = try {
        factory.create(lastDisplayId, lastHostToken, session.viewport) { show, focused -> sessions[key]?.let { quietly { it.client.onImeRequest(show, focused) } } }
      } catch (e: Exception) { failed = e; null }
      if (surface == null) {
        sessions.remove(key)
        quietly { session.client.onError(SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED) }
        gone(key)
        if (failed == null) failed = IllegalStateException("no React host for the -1 surface")
        continue
      }
      session.surface = surface
      if (session.dormant) quietly { surface.setDormant(true) }
      try {
        session.client.onSurface(surface.surfacePackage, session.id)
      } catch (e: Exception) {
        release(key)
        gone(key)
      }
    }
    visibilityChanged()
    failed?.let { throw it }
  }

  private fun release(key: Any) {
    val session = sessions.remove(key) ?: return
    quietly { session.surface?.release() }
    visibilityChanged()
  }

  /** The pool gave up on Shell 1: drop every session; each client shows its placeholder and reconnects. */
  fun failAll() {
    for ((key, session) in sessions.entries.toList()) {
      sessions.remove(key)
      quietly { session.surface?.release() }
      quietly { session.client.onError(SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED) }
      gone(key)
    }
    visibilityChanged()
  }

  private fun visibilityChanged() {
    val now = anyVisible
    if (now == lastAnyVisible) return
    lastAnyVisible = now
    quietly { onAnyVisible(now) }
  }

  /** A surface that throws is broken: release it and tell its client to reconnect. */
  private inline fun guard(key: Any, block: () -> Unit) {
    try {
      block()
    } catch (e: Exception) {
      val session = sessions.remove(key) ?: return
      quietly { session.surface?.release() }
      quietly { session.client.onError(SurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED) }
      gone(key)
      visibilityChanged()
    }
  }

  private fun reject(client: Client, code: Int) {
    quietly { client.onError(code) }
    if (client.key !in sessions) gone(client.key)
  }

  private fun gone(key: Any) = quietly { onClientGone(key) }

  private inline fun quietly(block: () -> Unit) {
    try { block() } catch (_: Exception) {}
  }
}
