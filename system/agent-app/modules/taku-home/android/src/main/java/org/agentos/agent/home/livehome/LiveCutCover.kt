package org.agentos.agent.home.livehome

/**
 * The live desktop's cover across a hot cut: a still picture of the last frame laid over the React view while the old
 * runtime goes and the new one mounts, then faded out once the new runtime has drawn.
 *
 * `ReactHost.reload` stops the surface, clears its view and starts the same surface on the new runtime. A JS
 * LayoutAnimation cannot span two runtimes, so without a cover every cut showed 0.23–0.45 s of bare wallpaper and then
 * popped the new screen in (Pixel 9, PR #198 round). With it the old frame stays on screen until the new one is up, and
 * the two cross-fade.
 *
 * Pure state machine; [Ops] does the views, bitmaps and timers (LiveHomeHost), so JVM tests drive every path. All calls
 * on one thread (main). Every way out releases the picture: the first frame (fade, then release), [TIMEOUT_MS] without
 * one (the same fade), a fade that never reports its end ([GUARD_MS]), and [clear] (fallback, detach, dispose).
 *
 * @param S one picture on screen (its view and bitmap); released exactly once.
 * @param onUncovered a cut stopped waiting (first frame, timeout or [clear]): the host settles what the old runtime
 *   asked for and the new one has not asked again (LiveChrome.settle).
 */
internal class LiveCutCover<S : Any>(private val ops: Ops<S>, private val onUncovered: () -> Unit = {}) {
  interface Ops<S> {
    /** The live view's current frame, or null when there is nothing worth keeping (not laid out, hidden, failed). */
    fun capture(): S?
    /** Puts [shot] on top of the live view, fully opaque, letting every touch through. */
    fun show(shot: S)
    /** Starts fading [shot] out; [done] once it is fully transparent (never, if the animation is cancelled). */
    fun reveal(shot: S, done: () -> Unit)
    /** Takes [shot] off screen and frees its bitmap; it is never shown again. */
    fun release(shot: S)
    /** Runs [task] after [delayMs] on the same thread; the returned function cancels it. */
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
  }

  /** The opaque picture waiting for the new runtime's first frame. */
  var cover: S? = null
    private set
  /** The picture fading out over the new frame. */
  var fading: S? = null
    private set
  /** A reload started and the new runtime has not drawn yet. */
  var pending = false
    private set

  private var timeout: (() -> Unit)? = null
  private var guard: (() -> Unit)? = null

  /** Right before `ReactHost.reload` (the same main-thread turn): keep the frame now on screen. */
  fun beforeReload() {
    pending = true
    timeout?.invoke()
    timeout = ops.schedule(TIMEOUT_MS) { timeout = null; uncover() }
    // Another cut before the last one drew: the picture already up is the last real frame (the view under it is
    // blank or half built), so it stays.
    if (cover != null) return
    val next = ops.capture() ?: return
    // The new picture goes on top before the fading one leaves, so nothing blank shows in between.
    ops.show(next)
    cover = next
    fading?.let { dropFade(it) }
  }

  /** The new runtime drew its first frame (TakuHomeBridge.reportReady). */
  fun onFirstFrame() = uncover()

  /** Everything off screen now: fallback to the golden desktop, the view left the window, the host is disposed. */
  fun clear() {
    timeout?.invoke(); timeout = null
    cover?.let { cover = null; ops.release(it) }
    fading?.let { dropFade(it) }
    if (pending) { pending = false; onUncovered() }
  }

  private fun uncover() {
    if (!pending) return
    pending = false
    timeout?.invoke(); timeout = null
    onUncovered()
    val shot = cover ?: return
    cover = null
    fading = shot
    guard = ops.schedule(GUARD_MS) { guard = null; finishFade(shot) }
    ops.reveal(shot) { finishFade(shot) }
  }

  private fun finishFade(shot: S) {
    if (fading !== shot) return
    dropFade(shot)
  }

  private fun dropFade(shot: S) {
    fading = null
    guard?.invoke(); guard = null
    ops.release(shot)
  }

  companion object {
    /** The cross-fade, ms: long enough to read as a glide, short enough that a tap right after lands on the new UI. */
    const val FADE_MS = 250L
    /** The longest a picture waits for the new runtime's first frame. Under the hot bundle's 3 s rollback watchdog. */
    const val TIMEOUT_MS = 2_500L
    /** A fade whose end never came (view detached mid-animation) is released after this. */
    const val GUARD_MS = FADE_MS + 500L
  }
}
