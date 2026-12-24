package org.agentos.agent.live.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.agentos.agent.home.assistant.HandWatch
import org.agentos.agent.live.skydive.SkydiveOptionClick
import org.agentos.agent.live.skydive.SkydiveOptionSpec
import org.agentos.agent.live.skydive.overlay.OverlayPalette
import org.json.JSONArray
import org.json.JSONObject

/**
 * Displays lightweight, clickable on-screen option pills placed directly by Skydive.
 *
 * Each pill owns its own WRAP_CONTENT system overlay window so touches anywhere else on screen
 * pass straight through to the underlying app without interference. Pills stay on screen until
 * tapped by the user (which immediately dismisses that pill and notifies Skydive), explicitly
 * cleared by Skydive (`@taku clear_options`), or the live session ends.
 *
 * All calls must run on the main thread.
 */
internal object OptionBubbleOverlay {
    private const val TAG = "TakuLiveOptions"
    private const val MAX_VISIBLE = 6
    private const val SETTLE_MS = 140L
    private const val MARGIN_X_DP = 12
    private const val TOP_MARGIN_DP = 76
    private const val BOTTOM_MARGIN_DP = 88
    private const val STACK_GAP_DP = 8

    private class Entry(
        val spec: SkydiveOptionSpec,
        val view: PillView,
        val rect: Rect,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private var visible = true

    fun show(
        context: Context,
        specs: List<SkydiveOptionSpec>,
        onClick: (SkydiveOptionClick) -> Unit,
    ): Int {
        if (specs.isEmpty()) return 0
        val app = context.applicationContext
        val windows = app.getSystemService(WindowManager::class.java)
        val screen = windows.maximumWindowMetrics.bounds
        val density = app.resources.displayMetrics.density
        var placed = 0
        for (spec in specs) {
            removeById(spec.id)
            while (entries.size >= MAX_VISIBLE) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                removeById(oldestKey)
            }
            if (attach(app, windows, screen, density, spec, onClick)) {
                placed++
            }
        }
        return placed
    }

    /** Hides or restores active option pills (e.g. when session pauses for a permission dialog or returns to panel). */
    fun setVisible(show: Boolean) {
        if (visible == show) return
        visible = show
        val visibility = if (show) View.VISIBLE else View.GONE
        for (entry in entries.values) {
            entry.view.visibility = visibility
        }
    }

    /** Snapshot of active pill bounds in physical screen pixels (for FrameFence exclusion). */
    fun rects(): List<Rect> = entries.values.map { Rect(it.rect) }

    /** Structured snapshot for Agent Open Access / diagnostics (`content://org.agentos.agent.widget-config`). */
    fun statusJson(): JSONObject {
        val items = JSONArray()
        for (entry in entries.values) {
            items.put(
                JSONObject()
                    .put("id", entry.spec.id)
                    .put("label", entry.spec.label)
                    .put("x", entry.spec.x)
                    .put("y", entry.spec.y)
                    .put("tone", entry.spec.tone)
                    .put("payload", entry.spec.payload ?: JSONObject.NULL)
                    .put("left", entry.rect.left)
                    .put("top", entry.rect.top)
                    .put("right", entry.rect.right)
                    .put("bottom", entry.rect.bottom),
            )
        }
        return JSONObject()
            .put("count", entries.size)
            .put("visible", visible)
            .put("items", items)
    }

    /** Clears all option pills when [target] is null/blank, or removes pills matching id/label. */
    fun clear(target: String? = null): Int {
        val needle = target?.trim()?.takeIf { it.isNotEmpty() }
        if (needle == null) {
            val count = entries.size
            clearAll()
            return count
        }
        val matchingKeys =
            entries.values
                .filter { it.spec.id.equals(needle, ignoreCase = true) || it.spec.label.equals(needle, ignoreCase = true) }
                .map { it.spec.id }
        matchingKeys.forEach(::removeById)
        return matchingKeys.size
    }

    fun clearAll() {
        val snapshot = entries.values.toList()
        entries.clear()
        visible = true
        for (entry in snapshot) {
            runCatching { entry.view.context.getSystemService(WindowManager::class.java).removeViewImmediate(entry.view) }
        }
    }

    val count: Int get() = entries.size

    private fun removeById(id: String): Boolean {
        val entry = entries.remove(id) ?: return false
        runCatching { entry.view.context.getSystemService(WindowManager::class.java).removeViewImmediate(entry.view) }
        return true
    }

    private fun attach(
        app: Context,
        windows: WindowManager,
        screen: Rect,
        density: Float,
        spec: SkydiveOptionSpec,
        onClick: (SkydiveOptionClick) -> Unit,
    ): Boolean {
        fun dp(v: Int) = (v * density).toInt()
        val maxWidth = (screen.width() - dp(MARGIN_X_DP * 2)).coerceAtLeast(dp(120))
        val pill =
            PillView(app, spec, maxWidth) {
                if (removeById(spec.id)) {
                    onClick(SkydiveOptionClick(id = spec.id, label = spec.label, payload = spec.payload))
                }
            }
        pill.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val w = pill.measuredWidth.coerceAtLeast(dp(64))
        val h = pill.measuredHeight.coerceAtLeast(dp(36))
        val minX = dp(MARGIN_X_DP)
        val maxX = (screen.width() - w - dp(MARGIN_X_DP)).coerceAtLeast(minX)
        val minY = dp(TOP_MARGIN_DP)
        val maxY = (screen.height() - h - dp(BOTTOM_MARGIN_DP)).coerceAtLeast(minY)

        val x = (spec.x - w / 2).coerceIn(minX, maxX)
        var y = (spec.y - h / 2).coerceIn(minY, maxY)
        val gap = dp(STACK_GAP_DP)
        val candidate = Rect(x, y, x + w, y + h)

        // Avoid stacking directly on top of another visible option pill.
        repeat(MAX_VISIBLE) {
            val hit = entries.values.firstOrNull { Rect.intersects(it.rect, candidate) } ?: return@repeat
            val below = hit.rect.bottom + gap
            val above = hit.rect.top - gap - h
            y =
                when {
                    below <= maxY -> below
                    above >= minY -> above
                    else -> (y + h + gap).coerceIn(minY, maxY)
                }
            candidate.set(x, y, x + w, y + h)
        }

        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                SessionNotice.WINDOW_TYPE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                this.x = x
                this.y = y
                if (Build.VERSION.SDK_INT >= 30) {
                    fitInsetsTypes = 0
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                title = "TakuLiveOption_${spec.id}"
            }

        return try {
            if (!visible) pill.visibility = View.GONE
            windows.addView(pill, params)
            if (visible) pill.animateIn()
            entries[spec.id] = Entry(spec, pill, candidate)
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "Cannot show option pill id=${spec.id}", error)
            false
        }
    }

    @SuppressLint("ViewConstructor")
    private class PillView(
        context: Context,
        spec: SkydiveOptionSpec,
        maxWidthPx: Int,
        private val onPressed: () -> Unit,
    ) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private val shownAt = SystemClock.uptimeMillis()
        private val spoken = context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        private var fired = false

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            filterTouchesWhenObscured = true
            if (!spoken) importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

            val padH = dp(14)
            val padV = dp(9)
            setPadding(padH, padV, padH, padV)
            elevation = 8f * density

            val (fillColor, strokeColor, textColor, dotColor) = paletteFor(spec.tone)
            val shape =
                GradientDrawable().apply {
                    setColor(fillColor)
                    cornerRadius = 22f * density
                    setStroke(dp(1).coerceAtLeast(1), strokeColor)
                }
            val rippleColor = ColorUtils.setAlphaComponent(textColor, 0x33)
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null)

            // Luminous accent dot
            val dotSize = dp(7)
            val dot =
                View(context).apply {
                    background =
                        GradientDrawable().apply {
                            this.shape = GradientDrawable.OVAL
                            setColor(dotColor)
                        }
                }
            addView(
                dot,
                LayoutParams(dotSize, dotSize).apply {
                    marginEnd = dp(8)
                },
            )

            // Crisp option label
            val labelView =
                TextView(context).apply {
                    text = spec.label
                    textSize = 13.5f
                    setTextColor(textColor)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = (maxWidthPx - padH * 2 - dotSize - dp(12)).coerceAtLeast(dp(60))
                }
            addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

            setOnClickListener {
                if (fired) return@setOnClickListener
                fired = true
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onPressed()
            }
        }

        fun animateIn() {
            alpha = 0f
            scaleX = 0.88f
            scaleY = 0.88f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(170L)
                .setInterpolator(OvershootInterpolator(1.25f))
                .start()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Never let accessibility-injected taps or an already-falling finger trigger an option pill.
            if (HandWatch.injected(event) || event.downTime < shownAt + SETTLE_MS) return true
            return super.dispatchTouchEvent(event)
        }

        override fun sendAccessibilityEvent(eventType: Int) = if (spoken) super.sendAccessibilityEvent(eventType) else Unit

        override fun requestSendAccessibilityEvent(
            child: View,
            event: AccessibilityEvent,
        ) = spoken && super.requestSendAccessibilityEvent(child, event)

        private fun dp(v: Int) = (v * density).toInt()

        private data class PillPalette(
            val fill: Int,
            val stroke: Int,
            val text: Int,
            val dot: Int,
        )

        private fun paletteFor(tone: String): PillPalette =
            when (tone) {
                "primary", "confirm" ->
                    PillPalette(
                        fill = OverlayPalette.LIGHT_CARD,
                        stroke = ColorUtils.setAlphaComponent(Color.BLACK, 0x1F),
                        text = OverlayPalette.LIGHT_CARD_TEXT,
                        dot = Color.parseColor("#16A34A"),
                    )

                "caution" ->
                    PillPalette(
                        fill = OverlayPalette.CARD,
                        stroke = ColorUtils.setAlphaComponent(Color.parseColor("#F59E0B"), 0x88),
                        text = OverlayPalette.CARD_TEXT,
                        dot = Color.parseColor("#F59E0B"),
                    )

                else ->
                    PillPalette(
                        fill = OverlayPalette.CARD,
                        stroke = OverlayPalette.CARD_RIM,
                        text = OverlayPalette.CARD_TEXT,
                        dot = OverlayPalette.BRAND,
                    )
            }
    }
}
