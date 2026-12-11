package org.agentos.agent.bridge.liveshell.overlay

/**
 * Who may take a touch on the live shell's full-screen overlay window (Wave 2B red line). Pure Kotlin; the window
 * ([OverlayWindowHost]) only applies the [TouchPlan] this answers.
 *
 * The overlay covers WeChat, Xiaohongshu and every other app, so the default — and every failure — is
 * [TouchPlan.PassThrough]: the whole window `FLAG_NOT_TOUCHABLE`, every touch goes to the app beneath. React may
 * claim rectangles ([setRegions]); the claim holds only for a lease. JS renews it while it is alive ([renew]); a JS
 * thread that stalls, throws ([fault]) or reloads stops renewing, and at the deadline ([expireIfDue], driven by the
 * window's main-thread timer, not by JS) the window falls back to pass-through. Bad input is never half applied: one
 * invalid rectangle releases everything.
 *
 * Units: rectangles arrive in dp (React layout units) and leave in px for the window.
 *
 * Thread-safe; [onPlan] runs on the calling thread, outside the lock.
 */
data class PxRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom
}

sealed class TouchPlan {
  data class PassThrough(val reason: String) : TouchPlan()
  data class Regions(val rects: List<PxRect>, val generation: Long) : TouchPlan()
}

class TouchableRegionController(
  private val clock: () -> Long = System::currentTimeMillis,
  /** Screen size in px, and px per dp. */
  private val screen: () -> Screen,
  private val onPlan: (TouchPlan) -> Unit = {},
  /** False while the window cannot take a region (not shown, no region API): claims are refused up front. */
  private val canClaim: () -> Boolean = { true },
) {
  data class Screen(val widthPx: Int, val heightPx: Int, val density: Float)

  data class Answer(val ok: Boolean, val code: String? = null, val regions: Int = 0, val leaseMs: Long = 0) {
    fun toMap(): Map<String, Any?> = mapOf("ok" to ok, "code" to code, "regions" to regions, "leaseMs" to leaseMs.toDouble())
  }

  private var plan: TouchPlan = TouchPlan.PassThrough(REASON_INITIAL)
  private var ids: List<String> = emptyList()
  private var deadline = 0L
  private var generation = 0L
  private var faults = 0
  private var lastRelease: String = REASON_INITIAL

  @get:Synchronized val current: TouchPlan get() = plan

  /** [raw]: `[{id, x, y, w, h}]` in dp. An empty list releases. Any invalid entry releases and answers its code. */
  fun setRegions(raw: List<Any?>?, leaseMs: Double? = null): Answer {
    val lease = leaseOf(leaseMs) ?: return releaseWith(REGION_BAD_LEASE)
    if (raw == null) return releaseWith(REGION_BAD_INPUT)
    if (raw.isEmpty()) {
      release(REASON_EMPTY)
      return Answer(true)
    }
    if (raw.size > MAX_REGIONS) return releaseWith(REGION_TOO_MANY)
    if (!(try { canClaim() } catch (_: RuntimeException) { false })) return releaseWith(REGION_UNSUPPORTED)
    val size = try { screen() } catch (_: RuntimeException) { return releaseWith(REGION_NO_SCREEN) }
    if (size.widthPx <= 0 || size.heightPx <= 0 || !(size.density > 0f)) return releaseWith(REGION_NO_SCREEN)
    val seen = HashSet<String>()
    val rects = ArrayList<PxRect>(raw.size)
    for (entry in raw) {
      val map = entry as? Map<*, *> ?: return releaseWith(REGION_BAD_INPUT)
      val id = map["id"] as? String
      if (id.isNullOrEmpty() || id.length > MAX_ID_CHARS || !seen.add(id)) return releaseWith(REGION_BAD_ID)
      val x = num(map["x"]); val y = num(map["y"]); val w = num(map["w"]); val h = num(map["h"])
      if (x == null || y == null || w == null || h == null || w <= 0.0 || h <= 0.0) return releaseWith(REGION_BAD_RECT)
      val left = Math.floor(x * size.density).coerceIn(0.0, size.widthPx.toDouble()).toInt()
      val top = Math.floor(y * size.density).coerceIn(0.0, size.heightPx.toDouble()).toInt()
      val right = Math.ceil((x + w) * size.density).coerceIn(0.0, size.widthPx.toDouble()).toInt()
      val bottom = Math.ceil((y + h) * size.density).coerceIn(0.0, size.heightPx.toDouble()).toInt()
      // Entirely off screen after clipping: nothing to claim, but not an error (a panel sliding out).
      if (right > left && bottom > top) rects += PxRect(left, top, right, bottom)
    }
    if (rects.isEmpty()) {
      release(REASON_EMPTY)
      return Answer(true)
    }
    val next = synchronized(this) {
      generation++
      ids = seen.toList()
      deadline = clock() + lease
      TouchPlan.Regions(rects, generation).also { plan = it }
    }
    onPlan(next)
    return Answer(true, regions = rects.size, leaseMs = lease)
  }

  /** Extends the lease of the current claim; false when there is none (it already expired or was released). */
  fun renew(leaseMs: Double? = null): Answer {
    val lease = leaseOf(leaseMs) ?: return Answer(false, REGION_BAD_LEASE)
    val renewed = synchronized(this) {
      val regions = plan as? TouchPlan.Regions ?: return Answer(false, REGION_NOT_CLAIMED)
      if (clock() >= deadline) null else { deadline = clock() + lease; regions.rects.size }
    }
    if (renewed == null) {
      // Renewed too late: the deadline passed before the timer fired. Expire now rather than resurrect the claim.
      expireIfDue()
      return Answer(false, REGION_NOT_CLAIMED)
    }
    return Answer(true, regions = renewed, leaseMs = lease)
  }

  fun clear(reason: String = REASON_CLEARED) = release(reason)

  /** A JS exception, a native failure applying the plan, a React context going away: release at once. */
  fun fault(reason: String) {
    synchronized(this) { faults++ }
    release("$REASON_FAULT:$reason")
  }

  /** The window's timer: releases when the lease ran out. True when it released. */
  fun expireIfDue(now: Long = clock()): Boolean {
    val due = synchronized(this) { plan is TouchPlan.Regions && now >= deadline }
    if (due) release(REASON_LEASE)
    return due
  }

  /** When the timer must next look, null while passing through. */
  @Synchronized fun nextDeadline(): Long? = if (plan is TouchPlan.Regions) deadline else null

  /** The touch guard: true only inside a live claim. */
  fun accepts(xPx: Float, yPx: Float, now: Long = clock()): Boolean {
    val (claim, expired) = synchronized(this) { (plan as? TouchPlan.Regions).let { it to (it != null && now >= deadline) } }
    if (claim == null) return false
    if (expired) { expireIfDue(now); return false }
    return claim.rects.any { it.contains(xPx, yPx) }
  }

  @Synchronized fun status(): Map<String, Any?> {
    val regions = plan as? TouchPlan.Regions
    return mapOf(
      "mode" to if (regions != null) "regions" else "passThrough",
      "regions" to (regions?.rects?.size ?: 0),
      "ids" to if (regions != null) ids else emptyList<String>(),
      "leaseRemainingMs" to (if (regions != null) (deadline - clock()).coerceAtLeast(0) else 0L).toDouble(),
      "lastRelease" to lastRelease,
      "faults" to faults,
    )
  }

  private fun releaseWith(code: String): Answer {
    release("$REASON_REJECTED:$code")
    return Answer(false, code)
  }

  private fun release(reason: String) {
    val next = synchronized(this) {
      lastRelease = reason
      val wasPassing = plan is TouchPlan.PassThrough
      ids = emptyList()
      deadline = 0L
      TouchPlan.PassThrough(reason).also { plan = it }.takeUnless { wasPassing }
    }
    // Already passing through: nothing for the window to do, but a repeated release is never an error.
    next?.let(onPlan)
  }

  private fun leaseOf(leaseMs: Double?): Long? {
    if (leaseMs == null) return DEFAULT_LEASE_MS
    if (!leaseMs.isFinite() || leaseMs < MIN_LEASE_MS) return null
    return leaseMs.toLong().coerceAtMost(MAX_LEASE_MS)
  }

  private fun num(value: Any?): Double? = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }

  companion object {
    const val MAX_REGIONS = 16
    const val MAX_ID_CHARS = 64
    const val DEFAULT_LEASE_MS = 3_000L
    const val MIN_LEASE_MS = 250.0
    const val MAX_LEASE_MS = 10_000L

    const val REASON_INITIAL = "initial"
    const val REASON_EMPTY = "empty"
    const val REASON_CLEARED = "cleared"
    const val REASON_LEASE = "leaseExpired"
    const val REASON_FAULT = "fault"
    const val REASON_REJECTED = "rejected"

    const val REGION_BAD_INPUT = "REGION_BAD_INPUT"
    const val REGION_BAD_ID = "REGION_BAD_ID"
    const val REGION_BAD_RECT = "REGION_BAD_RECT"
    const val REGION_BAD_LEASE = "REGION_BAD_LEASE"
    const val REGION_TOO_MANY = "REGION_TOO_MANY"
    const val REGION_NO_SCREEN = "REGION_NO_SCREEN"
    const val REGION_NOT_CLAIMED = "REGION_NOT_CLAIMED"
    const val REGION_UNSUPPORTED = "REGION_UNSUPPORTED"

    /** Android's touch-occlusion limit for an untrusted overlay (InputManager.getMaximumObscuringOpacityForTouch). */
    const val MAX_OBSCURING_ALPHA = 0.8f

    /**
     * The window's opacity. An untrusted overlay above this opacity makes Android 12+ drop every touch that passes
     * through it to another app: exactly the "stuck WeChat" failure. Trusted overlays may draw at 1.
     */
    fun windowAlpha(trusted: Boolean): Float = if (trusted) 1f else MAX_OBSCURING_ALPHA
  }
}
