package org.agentos.agent.live.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.agentos.agent.home.assistant.HandWatch
import org.agentos.agent.live.skydive.SkydiveQuestion
import org.agentos.agent.live.skydive.overlay.OverlayPalette

/**
 * Asks the user something in the middle of a session, next to the place it is about. Main thread.
 *
 * It counts down, and what happens at zero is said on the button it happens to: nothing means no, unless the user has
 * switched on automatic approval. Taps of an accessibility service are not the user's and do nothing here.
 */
internal object QuestionBubble {
    private val main = Handler(Looper.getMainLooper())
    private var shown: View? = null

    /** [at]: the place it is about, in pixels of the screen. [answer] is called once, with null when the time is up. */
    fun show(
        context: Context,
        question: SkydiveQuestion,
        at: Point,
        answer: (Boolean?) -> Unit,
    ): Boolean {
        hide()
        val app = context.applicationContext
        val windows = app.getSystemService(WindowManager::class.java)
        val screen = windows.maximumWindowMetrics.bounds
        val density = app.resources.displayMetrics.density

        fun dp(value: Int) = (value * density).toInt()
        val width = minOf(screen.width() - dp(32), dp(340))
        lateinit var bubble: Bubble
        bubble =
            Bubble(app, question) { yes ->
                if (shown === bubble) {
                    hide()
                    answer(yes)
                }
            }
        bubble.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val params =
            WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                SessionNotice.WINDOW_TYPE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = (at.x - width / 2).coerceIn(dp(16), screen.width() - width - dp(16))
                y = beside(at.y, bubble.measuredHeight, screen.height(), gap = dp(GAP_DP), top = dp(TOP_DP), bottom = dp(BOTTOM_DP))
                // Measured from the edge of the glass, like the place it is about.
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "TakuLiveQuestion"
                windowAnimations = android.R.style.Animation_Toast
            }
        return try {
            windows.addView(bubble, params)
            shown = bubble
            bubble.start()
            true
        } catch (error: RuntimeException) {
            Log.w("TakuLive", "A question cannot be shown", error)
            false
        }
    }

    fun hide() {
        val view = shown ?: return
        shown = null
        main.removeCallbacksAndMessages(null)
        runCatching { view.context.getSystemService(WindowManager::class.java).removeView(view) }
    }

    @SuppressLint("ViewConstructor")
    private class Bubble(
        context: Context,
        private val question: SkydiveQuestion,
        private val done: (Boolean?) -> Unit,
    ) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private val shownAt = SystemClock.uptimeMillis()
        private val ends = shownAt + question.millis
        private val yes = button(OverlayPalette.LIGHT_CARD, OverlayPalette.LIGHT_CARD_TEXT, question.yes) { done(true) }
        private val no = button(ColorUtils.setAlphaComponent(OverlayPalette.CARD_TEXT, 0x1f), OverlayPalette.CARD_TEXT, question.no) { done(false) }
        private val spoken = context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

        init {
            orientation = VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background =
                GradientDrawable().apply {
                    setColor(OverlayPalette.CARD)
                    cornerRadius = 26 * density
                    setStroke(dp(1), OverlayPalette.CARD_RIM)
                }
            // Other apps may not lie about what is under the button.
            filterTouchesWhenObscured = true
            // The services that operate the screen must find nothing to press. A screen reader has to.
            if (!spoken) importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(text(question.title, 16f, OverlayPalette.CARD_TEXT, medium = true))
            question.detail?.let {
                addView(
                    text(it, 14f, ColorUtils.setAlphaComponent(OverlayPalette.CARD_TEXT, 0xb3), medium = false).apply {
                        maxLines = 5
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) },
                )
            }
            addView(
                LinearLayout(context).apply {
                    addView(no, LayoutParams(0, dp(48), 1f))
                    addView(yes, LayoutParams(0, dp(48), 1f).apply { marginStart = dp(10) })
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) },
            )
            count()
        }

        fun start() = tick()

        private fun tick() {
            val left = ends - SystemClock.uptimeMillis()
            if (left <= 0) return done(if (question.auto) true else null)
            count()
            main.postDelayed(::tick, left % 1_000 + 1)
        }

        private fun count() {
            val seconds = (ends - SystemClock.uptimeMillis() + 999) / 1_000
            if (question.auto) yes.text = "${question.yes} · $seconds" else no.text = "${question.no} · $seconds"
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Neither the assistant's own finger nor one that was already on its way to the app below.
            if (HandWatch.injected(event) || event.downTime < shownAt + SETTLE_MS) return true
            return super.dispatchTouchEvent(event)
        }

        // The screen service takes whoever announces a window for the app in front.
        override fun sendAccessibilityEvent(eventType: Int) = if (spoken) super.sendAccessibilityEvent(eventType) else Unit

        override fun requestSendAccessibilityEvent(
            child: View,
            event: AccessibilityEvent,
        ) = spoken && super.requestSendAccessibilityEvent(child, event)

        private fun dp(value: Int) = (value * density).toInt()

        private fun text(
            words: String,
            size: Float,
            ink: Int,
            medium: Boolean,
        ) = TextView(context).apply {
            text = words
            textSize = size
            setTextColor(ink)
            typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            setLineSpacing(0f, 1.15f)
        }

        private fun button(
            fill: Int,
            ink: Int,
            words: String,
            press: () -> Unit,
        ) = text(words, 15f, ink, medium = true).apply {
            gravity = Gravity.CENTER
            isClickable = true
            val shape =
                GradientDrawable().apply {
                    setColor(fill)
                    cornerRadius = 24 * density
                }
            background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ink, 0x24)), shape, null)
            setOnClickListener { press() }
        }
    }

    private const val GAP_DP = 44
    private const val TOP_DP = 64
    private const val BOTTOM_DP = 40

    /** Nobody reads a question faster than this. */
    private const val SETTLE_MS = 350L
}

/** Above the place it is about, or below when there is no room. It never covers what the user is to judge. */
internal fun beside(
    at: Int,
    height: Int,
    screen: Int,
    gap: Int,
    top: Int,
    bottom: Int,
): Int {
    val above = at - gap - height
    val below = maxOf(at + gap, top)
    return when {
        above >= top -> above
        below + height <= screen - bottom -> below
        // No room on either side, which takes a very small window.
        else -> top
    }
}
