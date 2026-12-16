package io.github.colonelpanic8.freefall.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import android.widget.Toast

/**
 * Short messages about a session while its panel is out of sight. Main thread.
 *
 * Not a Toast: Android drops the toasts of an app that is not in front after a few in a row, and shows the next one
 * only when the last has faded out. "Go ahead" must neither get lost nor arrive a second late.
 */
internal object SessionNotice {
    private val main = Handler(Looper.getMainLooper())
    private var shown: TextView? = null
    private var toast: Toast? = null

    /** Replaces the message before it at once. */
    fun show(
        context: Context,
        message: CharSequence,
        forMs: Long = SHORT_MS,
    ) {
        val app = context.applicationContext
        val view = if (spoken(app)) null else shown ?: attach(app)
        if (view == null) {
            hide()
            toast?.cancel()
            toast = Toast.makeText(app, message, if (forMs > SHORT_MS) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).also(Toast::show)
            return
        }
        view.text = message
        main.removeCallbacksAndMessages(null)
        main.postDelayed(::hide, forMs)
    }

    /** Takes [message] away early if it is still the one on screen. */
    fun drop(message: CharSequence) {
        if (shown?.text?.toString() == message.toString()) hide()
    }

    private fun hide() {
        val view = shown ?: return
        shown = null
        main.removeCallbacksAndMessages(null)
        runCatching { view.context.getSystemService(WindowManager::class.java).removeView(view) }
    }

    /** TalkBack reads a toast aloud. The window below is silent. */
    private fun spoken(context: Context) =
        context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    private fun attach(context: Context): TextView? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val density = context.resources.displayMetrics.density
        val view = Pill(context, density)
        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WINDOW_TYPE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = (BOTTOM_DP * density).toInt()
                title = "TakuLiveNotice"
                windowAnimations = android.R.style.Animation_Toast
                // Above this Android refuses touches that pass through to the app below.
                alpha = MAX_OBSCURING_ALPHA
            }
        return try {
            context.getSystemService(WindowManager::class.java).addView(view, params)
            shown = view
            view
        } catch (_: RuntimeException) {
            null
        }
    }

    /** The screen service takes whoever announces a window for the app in front, so this one announces nothing. */
    @SuppressLint("ViewConstructor", "AppCompatCustomView")
    private class Pill(
        context: Context,
        density: Float,
    ) : TextView(context) {
        init {
            val side = (18 * density).toInt()
            val edge = (11 * density).toInt()
            setPadding(side, edge, side, edge)
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxWidth = (320 * density).toInt()
            background =
                GradientDrawable().apply {
                    setColor(Color.BLACK)
                    cornerRadius = 24 * density
                }
        }

        override fun sendAccessibilityEvent(eventType: Int) = Unit

        override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) = Unit
    }

    /**
     * The type INTERNAL_SYSTEM_WINDOW allows. TYPE_APPLICATION_OVERLAY needs SYSTEM_ALERT_WINDOW, which only debug
     * builds hold, so it would work in every test and fail on the phone.
     */
    @Suppress("DEPRECATION")
    const val WINDOW_TYPE = WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
    const val SHORT_MS = 2_000L
    const val LONG_MS = 4_000L
    private const val BOTTOM_DP = 56
    private const val MAX_OBSCURING_ALPHA = 0.8f
}
