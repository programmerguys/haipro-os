/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/**
 * The island-native Fusion line (FM-C1, contract 2.6 / 3.9): the 2 dp line and its halo under the camera, the
 * optional idle plate behind them, and the camera region as a tap target. One small view inside the status bar,
 * beside the capsule, positioned from the real cutout ([IslandCameraGeometry]) — not inside [IslandCapsuleView]:
 * an activity with a line and no `compact` has no capsule to draw in, and the halo spills past the capsule's bounds.
 *
 * It paints what [IslandFusionGeometry.Line] says for the current time and asks for another frame only while that
 * frame is moving (a sweep, a fade, a flash), so a still line or an off one costs nothing per frame. It reads no
 * policy while drawing: [IslandFusion] hands it a [IslandFusionGeometry.Spec] once per layout pass.
 *
 * Layers, bottom to top (board: the halo sits behind the black notch, so the black stays pure black and only the 2 dp
 * line lies on it): [IslandFusionHalo] (a sibling below the capsule), the capsule, then this view's plate, track
 * and line. The plate covers the halo the same way, since the halo is in the view underneath.
 */
internal class IslandFusionLine(context: Context, private val spec: IslandFusionGeometry.Spec,
        private val tap: () -> Unit) : View(context) {
    val line = IslandFusionGeometry.Line(spec)
    /** The halo, drawn by a sibling view under the capsule from this view's [line] and camera position. */
    val halo = IslandFusionHalo(context, spec, this)
    private val plate = IslandFusionPlate()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    /** The camera centre in this view's pixels. */
    var cx = 0f
        private set
    var cy = 0f
        private set
    var backed = false
        private set
    private var drawPlate = false
    private var thinking = false
    private var reduced = false
    var targetActive = false
        private set
    private val epoch = SystemClock.uptimeMillis()
    private var downX = 0f
    private var downY = 0f
    private var tracking = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** One layout pass's input (main thread). [label] names the activity the camera target opens. */
    /** [mode] is the activity's own mode; [hidden] covers it without changing it (so showing again does not flash). */
    fun render(cameraX: Float, cameraY: Float, mode: String, hidden: Boolean, value: Float, tone: String,
            backedByCapsule: Boolean, plate: Boolean, target: Boolean, label: String?, resumed: Boolean) {
        cx = cameraX
        cy = cameraY
        reduced = !ValueAnimator.areAnimatorsEnabled()
        line.update(mode, value, tone, hidden, reduced, resumed, SystemClock.uptimeMillis())
        backed = backedByCapsule || plate
        drawPlate = plate
        dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        thinking = !hidden && (mode == IslandFusionGeometry.SWEEP || mode == IslandFusionGeometry.PROGRESS)
        if (targetActive != target) {
            targetActive = target
            isClickable = target
            importantForAccessibility = if (target) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        contentDescription = if (target) label else null
        invalidate()
        halo.invalidate()
    }

    private var dark = false

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        var next = Long.MAX_VALUE
        if (drawPlate) next = plate.draw(canvas, spec, cx, cy, now - epoch, thinking, reduced,
            if (dark) IslandFusionTokens.rimDark else IslandFusionTokens.rimLight)
        val frame = line.frame(now, backed)
        if (frame.visible()) drawLine(canvas, frame)
        if (frame.animating) next = 0
        if (next == 0L) postInvalidateOnAnimation()
        else if (next != Long.MAX_VALUE) postInvalidateDelayed(next)
    }

    private fun drawLine(canvas: Canvas, frame: IslandFusionGeometry.Frame) {
        val track = IslandFusionGeometry.line(spec, cx, cy)
        val radius = spec.lineRadius * spec.density
        if (frame.lineAlpha <= 0f) return
        if (frame.track) {
            linePaint.color = IslandFusionTokens.track
            linePaint.alpha = ((IslandFusionTokens.track ushr 24) * frame.lineAlpha).toInt()
            rect.set(track.left, track.top, track.right, track.bottom)
            canvas.drawRoundRect(rect, radius, radius, linePaint)
        }
        val left = track.left + track.width() * frame.start
        linePaint.color = frame.color
        linePaint.alpha = (255 * frame.lineAlpha).toInt()
        rect.set(left, track.top, left + track.width() * frame.width, track.bottom)
        canvas.drawRoundRect(rect, radius, radius, linePaint)
    }

    /** The camera region is a target only with `tapTarget: "camera"` and no capsule; a vertical drag stays the shade's. */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!targetActive) return false
        val target = IslandFusionGeometry.cameraTarget(spec, cx, cy)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = target.contains(event.x, event.y)
                downX = event.x
                downY = event.y
                return tracking
            }
            MotionEvent.ACTION_MOVE -> if (tracking) {
                val slop = ViewConfiguration.get(context).scaledTouchSlop
                if (abs(event.y - downY) > slop || abs(event.x - downX) > slop) {
                    tracking = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return false
                }
            }
            MotionEvent.ACTION_UP -> if (tracking) {
                tracking = false
                if (target.contains(event.x, event.y)) performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> tracking = false
        }
        return tracking
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (targetActive) tap()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (targetActive) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        // Hidden with the status bar (immersive, a full-screen app): no frames are drawn, so the loop stops; draw
        // the current state at once when it comes back.
        if (isVisible) invalidate()
    }
}

/**
 * The line's halo (contract 2.6): an orange ellipse, 76 × 10 at cy + 17, blurred like the board's CSS `blur(7px)`.
 * A separate view so it can sit under the capsule (board: behind the notch) while the line itself lies over it;
 * same box as [owner], which holds the state. Never a touch target.
 */
internal class IslandFusionHalo(context: Context, private val spec: IslandFusionGeometry.Spec,
        private val owner: IslandFusionLine) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private var blurPx = -1f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false

    override fun onDraw(canvas: Canvas) {
        val frame = owner.line.frame(SystemClock.uptimeMillis(), owner.backed)
        if (frame.haloAlpha > 0f) {
            val blur = blurRadius(spec.density * IslandFusionTokens.haloBlurDp)
            if (blur != blurPx) {
                blurPx = blur
                paint.maskFilter = if (blur > 0f) BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL) else null
            }
            val halo = IslandFusionGeometry.halo(spec, owner.cx, owner.cy)
            paint.color = IslandFusionTokens.halo
            paint.alpha = (255 * frame.haloAlpha).toInt()
            rect.set(halo.left, halo.top, halo.right, halo.bottom)
            canvas.drawOval(rect, paint)
        }
        if (frame.animating) postInvalidateOnAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate()
    }

    companion object {
        /**
         * CSS `blur(r)` is a Gaussian with standard deviation r; Skia turns a [BlurMaskFilter] radius into
         * σ = 0.57735 · radius + 0.5. So the radius for σ pixels is (σ − 0.5) / 0.57735 (σ = 7 dp → ≈ 11.3 dp at 2.625).
         */
        fun blurRadius(sigmaPx: Float): Float = if (sigmaPx <= 0.5f) 0f else (sigmaPx - 0.5f) / 0.57735f
    }
}

/**
 * What the island draws for Fusion (FM-C1, contract 3.9), decided once per presenter layout pass on SystemUI's main
 * thread: which activity owns the line (the first, in island order, whose payload carries `fusion.line` — the parser
 * already limited `fusion` to Taku Agent), whether it shows now, the lit line's deadline, the camera tap target, the
 * idle plate and the one-line hint.
 *
 * An activity with `fusion.line` and no `compact` takes no capsule: the capsule rules never see it
 * ([IslandActivity.compactVisible] is false), only this class does.
 *
 * Hidden — the line fades, no new hint, the target is off — while the card is open, on the lock screen (the status
 * bar is under the keyguard), with the shade or a pinned heads-up over the top, in landscape (the camera is at a
 * side), or while the status bar itself is hidden. A lit line's deadline keeps running while hidden.
 */
internal class IslandFusion(private val context: Context, private val handler: Handler,
        private val relayout: () -> Unit, private val tap: (String) -> Unit) {
    /** What the presenter knows about the surface this pass. */
    data class Host(
        val shown: Boolean,
        val capsuleVisible: Boolean,
        /** The camera centre in the status bar's pixels, and the bar's height. */
        val cameraX: Int, val cameraY: Float, val barHeight: Int,
    )

    private val spec = IslandFusionGeometry.Spec(context.resources.displayMetrics.density).also(::tokens)
    /**
     * This process's start: for [IslandStateCells.RESTORE_WINDOW_MS] after it, hints already in the payloads are
     * taken as seen (a SystemUI restart does not replay them) and a saved lit line may still be adopted. Measured here,
     * not from the state snapshot, which loads asynchronously and may arrive after the first notifications.
     */
    private val startedAt = SystemClock.elapsedRealtime()

    private fun restoring() = SystemClock.elapsedRealtime() - startedAt < IslandStateCells.RESTORE_WINDOW_MS
    private var bar: ViewGroup? = null
    private var view: IslandFusionLine? = null
    private var hint: IslandFusionHint? = null
    private var hintKey: String? = null
    /** The last hint signature seen per activity: a hint shows once, when its signature first appears. */
    private val seenHints = mutableMapOf<String, String>()
    private var nativeLine = true
    private var shown = false
    private var lineKey: String? = null
    private var lineMode = IslandFusionGeometry.OFF
    private var drawnMode = IslandFusionGeometry.OFF
    private var targetKey: String? = null
    private var plate = false
    private var lineFits = true
    // The lit line (contract 2.7.2): lit for LIT_MS from the moment SystemUI first draws it, kept in the state cell.
    private var litKey: String? = null
    private var litSinceWall = 0L
    private var litUntilWall = 0L
    private var pendingLit: IslandStateCells.Lit? = null
    private var resumeNext = false
    private val litTimeout = Runnable { relayout() }

    /** [below]: the capsule; the halo goes directly under it, the line on top of everything. */
    fun attach(host: ViewGroup, below: View? = null) {
        if (bar === host) return
        detach()
        bar = host
        view = IslandFusionLine(host.context, spec) { targetKey?.let(tap) }.also {
            val index = below?.let(host::indexOfChild)?.takeIf { i -> i >= 0 } ?: 0
            host.addView(it.halo, index, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))
            host.addView(it, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))
        }
    }

    fun detach() {
        closeHint()
        view?.let { bar?.removeView(it.halo); bar?.removeView(it) }
        view = null
        bar = null
    }

    /**
     * The previous process's lit line; adopted by the first pass that finds its activity, within the window. The
     * snapshot may arrive after that activity was already seen and lit afresh: then the saved deadline replaces the
     * fresh one (the flash already shown cannot be taken back, but the line does not stay lit for another 10 s).
     */
    fun restore(lit: IslandStateCells.Lit?) {
        if (lit == null) return
        val now = System.currentTimeMillis()
        if (litKey == lit.key && restoring()) {
            if (lit.until < litUntilWall) {
                litSinceWall = lit.since
                litUntilWall = lit.until
                IslandLiveState.saveLit(lit.key, litSinceWall, litUntilWall)
                relayout()
            }
            return
        }
        if (litKey == null && lit.until > now) {
            pendingLit = lit
            relayout()
        }
    }

    fun layout(items: List<IslandStore.Entry<IslandActivity>>, host: Host) {
        val params = IslandFusionParams.current()
        tokens(spec)
        params.apply(spec)
        nativeLine = params.nativeLine
        shown = host.shown && nativeLine
        val now = System.currentTimeMillis()
        val withFusion = items.filter { it.data.payload.optJSONObject("fusion") != null }
        val owner = withFusion.firstOrNull { it.data.payload.getJSONObject("fusion").has("line") }
        val wire = owner?.data?.payload?.getJSONObject("fusion")?.getJSONObject("line")
        lineKey = owner?.key
        lineMode = wire?.optString("mode", IslandFusionGeometry.OFF) ?: IslandFusionGeometry.OFF
        val tone = wire?.optString("tone", IslandFusionGeometry.BRAND) ?: IslandFusionGeometry.BRAND
        val value = if (wire?.has("value") == true) wire.getDouble("value").toFloat() else Float.NaN
        trackLit(owner?.key, lineMode, now, restoring())
        val lit = lineMode == IslandFusionGeometry.LIT
        val effective = if (lit && now >= litUntilWall) IslandFusionGeometry.OFF else lineMode
        drawnMode = if (shown) effective else IslandFusionGeometry.OFF
        val targetOwner = withFusion.firstOrNull { it.data.payload.getJSONObject("fusion").optString("tapTarget") == "camera" }
        targetKey = targetOwner?.key?.takeIf { shown && !host.capsuleVisible }
        plate = shown && params.idlePlate && !host.capsuleVisible
        lineFits = IslandFusionGeometry.lineFits(spec, host.cameraY, host.barHeight.toFloat())
        place(host)
        view?.render(host.cameraX - viewLeft, host.cameraY - viewTop, effective, !shown, value, tone, host.capsuleVisible,
            plate, targetKey != null, targetOwner?.data?.title, resumeNext)
        resumeNext = false
        hints(items)
    }

    private var viewLeft = 0f
    private var viewTop = 0f
    /** The camera centre in screen pixels, for `state` (device scripts tap it). */
    private var cameraScreenX = 0f
    private var cameraScreenY = 0f

    private fun place(host: Host) {
        val v = view ?: return
        val parent = bar ?: return
        val origin = IntArray(2)
        parent.getLocationOnScreen(origin)
        cameraScreenX = origin[0] + host.cameraX.toFloat()
        cameraScreenY = origin[1] + host.cameraY
        val box = IslandFusionGeometry.clipped(IslandFusionGeometry.view(spec, host.cameraX.toFloat(), host.cameraY),
            host.barHeight.toFloat())
        viewLeft = box.left
        viewTop = box.top
        val params = FrameLayout.LayoutParams(kotlin.math.ceil(box.width()).toInt().coerceAtLeast(1),
            kotlin.math.ceil(box.height()).toInt().coerceAtLeast(1), Gravity.TOP or Gravity.LEFT)
        params.leftMargin = Math.round(box.left) - parent.paddingLeft
        params.topMargin = Math.round(box.top) - parent.paddingTop
        val previous = v.layoutParams as? FrameLayout.LayoutParams
        if (previous == null || previous.width != params.width || previous.height != params.height ||
            previous.leftMargin != params.leftMargin || previous.topMargin != params.topMargin) {
            v.layoutParams = params
            v.halo.layoutParams = FrameLayout.LayoutParams(params.width, params.height, params.gravity).also {
                it.leftMargin = params.leftMargin
                it.topMargin = params.topMargin
            }
        }
        // Drawn coordinates are relative to where the view actually lands (margins are whole pixels).
        viewLeft = (params.leftMargin + parent.paddingLeft).toFloat()
        viewTop = (params.topMargin + parent.paddingTop).toFloat()
    }

    /**
     * The lit deadline: set when SystemUI first sees activity [key] lit (or adopted from the previous process, then
     * drawn without a second flash), cleared when the line leaves `lit` or its activity ends. Saved to the cell.
     */
    private fun trackLit(key: String?, mode: String, now: Long, restoring: Boolean) {
        val restored = pendingLit
        if (key != null && mode == IslandFusionGeometry.LIT) {
            if (litKey != key) {
                val adopted = IslandStateCells.restoreLit(restored, listOf(key))
                litKey = key
                if (adopted != null && adopted.until > now) {
                    litSinceWall = adopted.since
                    litUntilWall = adopted.until
                    resumeNext = true
                } else {
                    litSinceWall = now
                    litUntilWall = now + IslandFusionGeometry.LIT_MS
                    IslandLiveState.saveLit(key, litSinceWall, litUntilWall)
                }
                pendingLit = null
            }
        } else if (litKey != null) {
            litKey = null
            litUntilWall = 0L
            IslandLiveState.clearLit()
        }
        // The previous process's lit line whose activity did not come back in the window: forgotten.
        if (pendingLit != null && !restoring) {
            pendingLit = null
            if (litKey == null) IslandLiveState.clearLit()
        }
        handler.removeCallbacks(litTimeout)
        if (litKey != null && litUntilWall > now) handler.postDelayed(litTimeout, litUntilWall - now)
    }

    /**
     * A hint shows once per signature (text, plain, ms) per activity, only while the island shows and outside a
     * restart's restore window (a hint is at most 6 s; one that was up when SystemUI died is not replayed). A hint
     * that arrives while hidden is dropped, never queued: nothing appears later on its own.
     */
    private fun hints(items: List<IslandStore.Entry<IslandActivity>>) {
        if (!shown) closeHint()
        else if (hintKey != null && items.none { it.key == hintKey }) closeHint()
        val keys = mutableSetOf<String>()
        for (item in items) {
            keys.add(item.key)
            val h = item.data.payload.optJSONObject("fusion")?.optJSONObject("hint")
            if (h == null) {
                seenHints.remove(item.key)
                continue
            }
            val signature = h.getString("text") + '\u0000' + h.optBoolean("plain") + '\u0000' + h.getInt("ms")
            if (seenHints.put(item.key, signature) == signature) continue
            if (!shown || restoring()) continue
            showHint(item.key, h.getString("text"), h.optBoolean("plain"), h.getInt("ms").toLong())
        }
        seenHints.keys.retainAll(keys)
    }

    private fun showHint(key: String, text: String, plain: Boolean, ms: Long) {
        val parent = bar ?: return
        closeHint()
        val created = try {
            IslandFusionHint(parent.context, spec, text, plain, ms, cameraScreenX, cameraScreenY) { ended -> if (hint === ended) { hint = null; hintKey = null } }
                .also { it.show() }
        } catch (failure: RuntimeException) {
            null
        }
        hint = created
        hintKey = created?.let { key }
    }

    private fun closeHint() {
        val h = hint ?: return
        hint = null
        hintKey = null
        h.close()
    }

    /** `state.presentation.fusion`: what is drawn now, for Agents and for Taku Agent's own checks. */
    fun state(): JSONObject = JSONObject()
        .put("nativeLine", nativeLine).put("features", features())
        .put("shown", shown).put("lineFits", lineFits)
        .put("cameraX", Math.round(cameraScreenX)).put("cameraY", Math.round(cameraScreenY))
        .put("line", lineKey?.let { key -> JSONObject().put("key", key).put("mode", lineMode).put("drawn", drawnMode)
            .put("litUntilWallMs", if (litKey == key) litUntilWall else JSONObject.NULL) } ?: JSONObject.NULL)
        .put("tapTarget", targetKey ?: JSONObject.NULL).put("plate", plate)
        .put("hint", hint?.let { JSONObject().put("key", hintKey).put("view", it.state()) } ?: JSONObject.NULL)

    companion object {
        /** `capabilities.features`: present only while `nativeLine` is on, so Taku Agent falls back to its own window. */
        fun features(): JSONArray = if (IslandFusionParams.current().nativeLine)
            JSONArray(listOf(IslandPayload.FEATURE_LINE, IslandPayload.FEATURE_HINT)) else JSONArray()

        /** The generated tokens as a [IslandFusionGeometry.Spec]; [IslandFusionParams.apply] then overrides. */
        fun tokens(s: IslandFusionGeometry.Spec) {
            val t = IslandFusionTokens
            s.lineWidth = t.lineWidthDp; s.lineHeight = t.lineHeightDp; s.lineRadius = t.lineRadiusDp
            s.lineOffsetY = t.lineOffsetYDp; s.sweepFraction = t.sweepFraction; s.progressMinFraction = t.progressMinFraction
            s.haloWidth = t.haloWidthDp; s.haloHeight = t.haloHeightDp; s.haloOffsetY = t.haloOffsetYDp
            s.haloOpacityRunning = t.haloOpacityRunning; s.haloOpacityDone = t.haloOpacityDone
            s.windowWidth = t.windowWidthDp; s.windowHeight = t.windowHeightDp
            s.windowOffsetX = t.windowOffsetXDp; s.windowOffsetY = t.windowOffsetYDp
            s.hintHeight = t.hintHeightDp; s.hintMinWidth = t.hintMinWidthDp; s.hintMaxWidth = t.hintMaxWidthDp
            s.hintTextPadding = t.hintTextPaddingDp; s.hintRadius = t.hintRadiusDp; s.hintOffsetY = t.hintOffsetYDp
            s.hintTextCenterY = t.hintTextCenterYDp; s.hintCheck = t.hintCheckDp; s.hintCheckGap = t.hintCheckGapDp
            s.capsuleHeight = t.capsuleHeightDp
            s.plateWidth = t.plateWidthDp; s.plateHeight = t.plateHeightDp; s.plateRadius = t.plateRadiusDp
            s.eyeWidth = t.eyeWidthDp; s.eyeHeight = t.eyeHeightDp; s.eyeRadius = t.eyeRadiusDp; s.eyeGap = t.eyeGapDp
            s.lineFadeMs = t.lineFadeMs; s.sweepMs = t.lineSweepMs; s.progressMs = t.lineProgressMs
            s.flashMs = t.flashMs; s.flashHoldMs = t.flashHoldMs; s.haloFadeMs = t.haloFadeMs; s.morphMs = t.notchMorphMs
            s.contentInDelayMs = t.cardContentInDelayMs; s.contentInMs = t.cardContentInMs; s.contentOutMs = t.cardContentOutMs
            s.reducedFadeMs = t.reducedFadeMs; s.blinkPeriodMs = t.idleBlinkPeriodMs; s.blinkMs = t.idleThinkDurationMs
            s.ease = t.easePoints; s.drawer = t.drawerPoints
            s.brand = t.brand; s.green = t.green; s.error = t.error
        }
    }
}
