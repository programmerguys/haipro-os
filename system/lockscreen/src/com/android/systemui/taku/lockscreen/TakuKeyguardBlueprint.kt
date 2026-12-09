package com.android.systemui.taku.lockscreen

import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.KeyguardClockInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.ClockSize
import com.android.systemui.keyguard.shared.model.BurnInModel
import com.android.systemui.keyguard.shared.model.KeyguardBlueprint
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.ui.view.layout.blueprints.DefaultKeyguardBlueprint
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.settings.UserTracker
import com.android.systemui.res.R
import com.android.systemui.shared.R as sharedR
import com.haipro.live.shell.ShellLivePolicy
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.combine
import org.json.JSONObject

/**
 * Taku's lock screen layout: the stock sections (clock, shortcuts, device entry, indication area,
 * notifications, accessibility, AOD) on top of the Taku background, plus the authenticated surface
 * (notification cards and the Taku button) and the lock status in the island. Keeping the stock sections keeps authentication,
 * biometric messages and accessibility exactly as upstream.
 */
@SysUISingleton
class TakuKeyguardBlueprint
@Inject
constructor(
    defaultBlueprint: DefaultKeyguardBlueprint,
    backgroundSection: TakuBackgroundSection,
    notificationSection: TakuNotificationSection,
    assistantSection: TakuAssistantSection,
    stockDateSection: TakuStockDateSection,
    lockStatusSection: TakuLockStatusSection,
    edgeGlowSection: TakuEdgeGlowSection,
    bouncerSection: TakuBouncerSection,
    unlockSlideSection: TakuUnlockSlideSection,
    // Not used here: injecting it registers `cmd statusbar lockscreen` with the Taku lock screen.
    @Suppress("UNUSED_PARAMETER") command: TakuLockscreenCommand,
) : KeyguardBlueprint {
    override val id: String = ID

    // The wallpaper sits below the notification panel (including its status bar); the cards sit
    // under every stock view (shortcuts, lock icon, indication text keep their touches); the Taku button
    // is on top. The AI edge glow covers the cards and stock views, under the Taku button, its menu and
    // the island strip. The stock-date section adds no view and must apply after the smartspace section.
    // The lock status is a strip at the camera that takes no touches. The bouncer section adds no
    // view to the keyguard root: it styles the bouncer, which is outside it. The unlock slide moves
    // the root itself and puts Taku Home's background under it, outside the root.
    override val sections: List<KeyguardSection> =
        listOf(backgroundSection, notificationSection) + defaultBlueprint.sections +
            listOf(edgeGlowSection, assistantSection, stockDateSection, lockStatusSection, bouncerSection, unlockSlideSection)

    companion object {
        const val ID = "taku"
    }
}

/**
 * Installs [TakuLockscreenBackgroundDrawable] below the notification panel and keyguard root.
 * The status bar lives in the panel, so an opaque root background would cover it.
 * It fades out as the device goes to sleep, so the always-on display stays black, and is fully
 * there the moment the device wakes ([TakuLockscreenPolicy.INSTANT_WAKE]). A sibling
 * instead of a root child, so it does not count as a visible view at y = 0 for the burn-in correction
 * that would push the large clock down.
 */
@SysUISingleton
class TakuBackgroundSection
@Inject
constructor(
    private val keyguardInteractor: KeyguardInteractor,
    private val powerInteractor: PowerInteractor,
    private val userTracker: UserTracker,
    @Background private val backgroundExecutor: Executor,
) : KeyguardSection() {
    private var drawable: TakuLockscreenBackgroundDrawable? = null
    private var root: ConstraintLayout? = null
    private var backgroundHost: View? = null
    private var showing = false
    private var binding: DisposableHandle? = null
    private val sync = ViewTreeObserver.OnPreDrawListener {
        syncHost()
        true
    }

    /** Underlay insertion anchor, outside the root's burn-in layout. */
    fun backgroundView(): View? = backgroundHost

    private fun syncHost() {
        val layer = root ?: return
        val host = backgroundHost ?: return
        val parent = layer.parent as? ViewGroup ?: return
        if (host.parent == null) {
            var panel = parent.findViewById<View>(R.id.notification_panel)
            while (panel != null && panel.parent !== parent) panel = panel.parent as? View
            val anchor = panel ?: layer
            parent.addView(host, parent.indexOfChild(anchor).coerceAtLeast(0),
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        host.visibility = if (showing) layer.visibility else View.INVISIBLE
        host.alpha = layer.alpha
        host.translationY = layer.translationY
    }

    override fun addViews(constraintLayout: ConstraintLayout) {
        if (root === constraintLayout && drawable != null) return
        root = constraintLayout
        drawable = TakuLockscreenBackgroundDrawable(constraintLayout.context, { userTracker.userId }, backgroundExecutor)
        backgroundHost = View(constraintLayout.context).apply {
            background = drawable
            visibility = View.INVISIBLE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        constraintLayout.viewTreeObserver.addOnPreDrawListener(sync)
        syncHost()
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        val background = drawable ?: return
        background.attach()
        binding?.dispose()
        binding = constraintLayout.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Awake (from the moment the screen starts to wake): opaque, so the wallpaper shows at
                // once. Going to sleep: 1 − doze amount, so it fades into a black always-on display.
                combine(powerInteractor.isAwake, keyguardInteractor.dozeAmount,
                    keyguardInteractor.isKeyguardShowing) { awake, amount, visible ->
                        visible to if (awake && TakuLockscreenPolicy.INSTANT_WAKE) 1f else 1f - amount
                    }
                    .collect { (visible, opacity) ->
                        showing = visible
                        background.alpha = (opacity * 255).toInt().coerceIn(0, 255)
                        syncHost()
                    }
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {}

    /**
     * `cmd statusbar lockscreen state` → `wallpaper`: where the lock screen's picture comes from
     * ([TakuLockscreenBackgroundDrawable.Source], null before it loads or when the Taku lock screen is
     * not installed) and the layer's current opacity (0 on a black always-on display). Main thread.
     */
    /** The unlock slide lifted the layer [offset] px; [beneath] is what shows under it. Main thread. */
    fun setSlide(offset: Float, beneath: Bitmap?) {
        drawable?.setSlide(offset, beneath)
        backgroundHost?.translationY = -offset
    }

    fun stateJson(): JSONObject = JSONObject()
        .put("source", drawable?.source?.id ?: JSONObject.NULL)
        .put("opacity", drawable?.let { it.alpha / 255.0 } ?: JSONObject.NULL)
        .put("installed", drawable != null && backgroundHost?.background === drawable)
        .put("bounds", drawable?.bounds?.toShortString() ?: JSONObject.NULL)
        .put("hostAlpha", backgroundHost?.alpha ?: JSONObject.NULL)

    override fun removeViews(constraintLayout: ConstraintLayout) {
        binding?.dispose()
        binding = null
        drawable?.detach()
        constraintLayout.viewTreeObserver.removeOnPreDrawListener(sync)
        backgroundHost?.let { (it.parent as? ViewGroup)?.removeView(it) }
        drawable = null
        backgroundHost = null
        root = null
        showing = false
    }
}

/**
 * The Taku clock draws its own date (Figma 979:468), so the stock Smartspace and legacy Slice dates
 * stay hidden while it is the current clock; other clock faces keep them. Placed after the stock
 * sections so its constraints win, and re-checked after every layout because the stock binder and
 * smartspace controller also change those views' visibility.
 */
@SysUISingleton
class TakuStockDateSection
@Inject
constructor(private val keyguardClockInteractor: KeyguardClockInteractor) : KeyguardSection() {
    private var root: ConstraintLayout? = null
    private val stockVisibility = mutableMapOf<View, Int>()
    private val enforce = ViewTreeObserver.OnGlobalLayoutListener { root?.let(::hideStockDate) }

    private val takuClock: Boolean get() = keyguardClockInteractor.currentClock.value is TakuClockController

    private fun hideStockDate(constraintLayout: ConstraintLayout) {
        if (!takuClock) {
            restoreStockDate()
            return
        }
        for (id in STOCK_DATE_IDS) {
            constraintLayout.findViewById<View>(id)?.let { view ->
                stockVisibility.putIfAbsent(view, view.visibility)
                if (view.visibility != View.GONE) view.visibility = View.GONE
            }
        }
    }

    private fun restoreStockDate() {
        for ((view, visibility) in stockVisibility) view.visibility = visibility
        stockVisibility.clear()
    }

    override fun addViews(constraintLayout: ConstraintLayout) {}

    override fun bindData(constraintLayout: ConstraintLayout) {
        if (root === constraintLayout) return
        root?.viewTreeObserver?.removeOnGlobalLayoutListener(enforce)
        restoreStockDate()
        root = constraintLayout
        hideStockDate(constraintLayout)
        constraintLayout.viewTreeObserver.addOnGlobalLayoutListener(enforce)
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        if (!takuClock) {
            for ((view, visibility) in stockVisibility) constraintSet.setVisibility(view.id, visibility)
            restoreStockDate()
            return
        }
        root?.let(::hideStockDate)
        for (id in STOCK_DATE_IDS) {
            constraintSet.setVisibility(id, View.GONE)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        constraintLayout.viewTreeObserver.removeOnGlobalLayoutListener(enforce)
        if (root === constraintLayout) {
            restoreStockDate()
            root = null
        }
    }

    private companion object {
        val STOCK_DATE_IDS = intArrayOf(
            // Lineage without a Smartspace provider uses this instead of date_smartspace_view.
            R.id.keyguard_slice_view,
            sharedR.id.date_smartspace_view,
            sharedR.id.date_smartspace_view_large,
            sharedR.id.weather_smartspace_view,
            sharedR.id.weather_smartspace_view_large,
        )
    }
}

/**
 * Taku lock-screen policy shared with the upstream hooks in `image/lockscreen`.
 *
 * Live-OS (C1): the tunable values are the `systemui.lockscreen.params` table
 * (spec/live-policy/tables/systemui.lockscreen.params.json), hot-swappable through the policy bus without
 * restarting SystemUI; each read is one volatile slot read ([ShellLivePolicy.Port]). The built-in table holds the
 * values this object had as constants. [SHOW_HOME_SURFACE_AT] and [EXIT_TO_HOME_AT] initialise an upstream
 * `const val` and stay compile-time constants.
 */
object TakuLockscreenPolicy {
    private val params = ShellLivePolicy.port("systemui.lockscreen.params")

    /**
     * Stock large clocks are designed for a 0.9 awake scale. Taku's outlines and top date already
     * have their final Figma dimensions, so normalize that baseline while preserving AOD's relative
     * shrink. Otherwise the 320 dp clock becomes 288 dp and the centred pivot moves its date down.
     */
    @JvmStatic
    fun clockScale(view: View, scale: Float): Float =
        if (view is TakuClockFaceView && params.bool("normalizeLargeClockScale")) scale / BurnInModel.MAX_LARGE_CLOCK_SCALE
        else scale

    /**
     * Notifications stay hidden on the lock screen until the user authenticates (face unlock keeps the
     * user on the lock screen; see docs/lock-screen.md). Applied in KeyguardNotificationVisibilityProvider,
     * which already re-filters when the keyguard's unlocked state changes.
     */
    val HIDE_NOTIFICATIONS_UNTIL_AUTHENTICATED: Boolean
        get() = params.bool("hideNotificationsUntilAuthenticated")

    /**
     * The tall clock while the notifications are collapsed, the compact one while the user drags them
     * open or they are open ([TakuLockscreenExpansion]). Authentication plays no part: it only decides
     * what the list may show. The stock rule keys off visible notifications instead. Used by the
     * panel hook in NotificationPanelViewController and by [TakuNotificationSection].
     */
    @JvmStatic
    fun clockSize(): ClockSize =
        if (notificationsExpanded && params.bool("compactClockWhenExpanded")) ClockSize.SMALL else ClockSize.LARGE

    /** Mirror of [TakuLockscreenExpansion.expanded] for the panel hook; main thread. */
    @JvmField
    @Volatile
    var notificationsExpanded = false

    /** Cards and the Taku button fade in and out over this time. */
    val FADE_MS: Long
        get() = params.number("fadeMs").toLong()

    /**
     * Waking the screen shows the lock screen at once, wallpaper and all (Figma 979:429), instead of
     * the stock fade from black. Hook in DozingToLockscreenTransitionViewModel (the keyguard root's
     * alpha); [TakuBackgroundSection] keeps the wallpaper opaque while awake.
     */
    val INSTANT_WAKE: Boolean
        get() = params.bool("instantWake")

    /**
     * Whether the light reveal scrim skips its animation (hook in LightRevealScrimInteractor): when the
     * screen turns on into the lock screen or its unlock screens, there is no black screen and no glow
     * spreading from the power button, fingerprint sensor or tap. Going to sleep and waking straight
     * into an app or Home (biometric wake-and-unlock) keep the stock animation.
     */
    @JvmStatic
    fun revealsInstantly(from: KeyguardState, to: KeyguardState): Boolean =
        INSTANT_WAKE && from in DARK_STATES && to in LOCK_SCREEN_STATES

    /**
     * The lock screen slides up as one layer under the finger ([TakuUnlockSlideSection]): true while it
     * is showing and needs no authentication. Read by the KeyguardInteractor hooks; main thread.
     */
    @JvmField
    @Volatile
    var slideToUnlock = false

    /** KeyguardInteractor.dismissAlpha hook: the sliding layer stays opaque instead of fading by 18 %. */
    @JvmStatic
    fun swipeAlpha(stockAlpha: Float): Float = if (slideToUnlock) 1f else stockAlpha

    /** KeyguardInteractor.keyguardTranslationY hook: no extra −180 dp shift of the children while sliding. */
    @JvmStatic
    fun swipeTranslationY(stockTranslationY: Float): Float = if (slideToUnlock) 0f else stockTranslationY

    /**
     * Swipe progress (dismiss amount) at which the live Home window is requested, replacing upstream's
     * 0.15 (KeyguardUnlockAnimationController hook). Requesting it starts "keyguard going away", which
     * fades the lock screen, so it waits until the layer has nearly left the screen. Home's window
     * fades in over the rest of the slide.
     */
    const val SHOW_HOME_SURFACE_AT = 0.95f

    /**
     * Swipe progress at which the keyguard exits to Home, replacing upstream's 0.3 (same hook): only
     * when the layer has left the screen, after a release past halfway or a fling. Upstream exits as
     * soon as the finger passes 30 %, which would cut the slide short.
     */
    const val EXIT_TO_HOME_AT = 1f

    private val DARK_STATES = setOf(KeyguardState.OFF, KeyguardState.DOZING, KeyguardState.AOD)
    private val LOCK_SCREEN_STATES =
        setOf(KeyguardState.LOCKSCREEN, KeyguardState.PRIMARY_BOUNCER, KeyguardState.ALTERNATE_BOUNCER)

    /** Figma 979:455 / 979:463: white at 92 % (`shortcutFillAlpha`) behind a `#1B1B1B` 24 dp icon. */
    private val SHORTCUT_FILL: Int
        get() = Color.argb(params.number("shortcutFillAlpha").toFloat(), 1f, 1f, 1f)
    private val SHORTCUT_ICON = Color.rgb(0x1B, 0x1B, 0x1B)

    /**
     * Shortcut button colours (hook in KeyguardQuickAffordanceViewBinder). The design only defines the
     * resting state; an activated shortcut (torch on) keeps the stock colours so it stays distinct.
     */
    @JvmStatic
    fun shortcutBackgroundColor(activated: Boolean, stockColor: Int): Int = if (activated) stockColor else SHORTCUT_FILL

    @JvmStatic
    fun shortcutIconColor(activated: Boolean, stockColor: Int): Int = if (activated) stockColor else SHORTCUT_ICON
}
