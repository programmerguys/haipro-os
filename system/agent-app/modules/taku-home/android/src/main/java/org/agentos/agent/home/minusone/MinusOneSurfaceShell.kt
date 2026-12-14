package org.agentos.agent.home.minusone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import org.agentos.agent.bridge.regions.RegionVisibility

/**
 * Feed can be enabled alone or with the live desktop. The desktop opt-in follows its breaker,
 * so recovering to native Home does not silently opt back into the same broken bundle.
 */
object MinusOneSurfaceFlag {
  const val FILE = "minus_one_surface"
  internal fun enabled(filesDir: File, sdk: Int, liveDesktop: Boolean): Boolean =
    sdk >= TakuSurfaceBrokerWire.MIN_SDK && (liveDesktop || runCatching { File(filesDir, FILE).exists() }.getOrDefault(false))
}

/**
 * Owns the -1 page's native host: one SurfaceView that carries the broker's SurfacePackage, the
 * connection state machine and the keyboard focus proxy. It lives as long as Home's screen, not as
 * long as the pager page.
 *
 * The SurfaceView itself must never leave its window while the page is alive: a SurfaceView
 * releases its child SurfacePackage in onDetachedFromWindow and cannot re-parent it afterwards
 * (AOSP SurfaceView.releaseSurfaces(true)). Home therefore keeps it in [MinusOneSurfaceLayer],
 * outside the pager, instead of inside the -1 page that the pager drops two pages away. Should it
 * still detach (Home's tree rebuilt), the session ends and the next attach builds a fresh surface.
 */
class MinusOneShellHost(context: Context) {
  val surfaceView: SurfaceView = SurfaceView(context).apply {
    // Above Home's wallpaper. The native AI entry and bookmark stay outside the child window.
    setCompositionOrder(1)
    alpha = 0f
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
  }

  /** Compose shows the native Feed until a child window is attached. */
  var live by mutableStateOf(false)
    private set

  private val main = Handler(Looper.getMainLooper())
  private var current: SurfaceControlViewHost.SurfacePackage? = null
  private var shellVisible = false
  private var covered = true
  private var progress = 0f
  private var active = false
  private var settled = false

  private val ime: ImeFocusProxy = ImeFocusProxy(object : ImeFocusProxy.Port {
    override fun grantEmbeddedFocus() { surfaceView.requestFocus() }
    override fun revokeEmbeddedFocus() { surfaceView.clearFocus() }
    override fun hideIme() { surfaceView.windowInsetsController?.hide(WindowInsets.Type.ime()) }
    override fun reportImeShown(shown: Boolean) = session.imeState(shown)
  })

  private val client: TakuSurfaceBrokerClient = TakuSurfaceBrokerClient(
    context = context.applicationContext,
    // The host window's input token: lets the embedded window hand touch gestures back to Home.
    hostToken = { surfaceView.rootSurfaceControl?.inputTransferToken },
    displayId = { surfaceView.display?.displayId ?: 0 },
    listener = object : TakuSurfaceBrokerClient.Listener {
      override fun onConnected() = session.onConnected()
      override fun onBrokerDied() { dropSurface(); session.onBrokerDied() }
      override fun onSurface(sessionId: Long, surfacePackage: SurfaceControlViewHost.SurfacePackage) {
        if (showSurface(surfacePackage)) session.onSurface(sessionId)
        else session.onError(TakuSurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED)
      }
      override fun onSuspended(sessionId: Long) {
        if (session.onSuspended(sessionId)) dropSurface()
      }
      override fun onError(code: Int) { dropSurface(); session.onError(code) }
      override fun onImeRequest(show: Boolean, embeddedWindowFocused: Boolean) {
        ime.onRemoteImeRequest(show, embeddedWindowFocused)
        // A keyboard the field already opened itself sends no new insets: settle a fresh grant on it now. Only
        // "visible" is restated; a stale "hidden" here must never close a keyboard that is up.
        if (show && surfaceView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) ime.onImeInsets(true)
      }
    },
  )

  val session: MinusOneShellSession = MinusOneShellSession(
    broker = client,
    scheduler = { delay, block -> val r = Runnable(block); main.postDelayed(r, delay); { main.removeCallbacks(r) } },
    onPhase = { phase ->
      live = phase == MinusOneShellSession.Phase.LIVE
      if (!live) ime.onSurfaceLost()
      updatePresentation()
      Log.i(TAG, "phase=$phase error=${session.lastError}")
    },
  )

  private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
    ime.onHostWindowFocus(it)
    RegionVisibility.focusChanged()
  }
  private val layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
    if (v.isAttachedToWindow) viewport(v)?.let(session::start)
  }

  init {
    surfaceView.addOnLayoutChangeListener(layoutListener)
    surfaceView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
      override fun onViewAttachedToWindow(v: View) {
        v.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        // The listener only reports future changes; re-read the current focus (detach set it false).
        ime.onHostAttached(v.hasWindowFocus())
        viewport(v)?.let(session::start)
      }
      override fun onViewDetachedFromWindow(v: View) {
        v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
        ime.onHostDetached()
        // The SurfaceView drops its SurfacePackage on detach; keeping LIVE would show an empty
        // (white) page forever. End the session; the attach above restarts it with a fresh surface.
        session.onHostDetached()
        dropSurface()
      }
    })
    surfaceView.setOnApplyWindowInsetsListener { v, insets ->
      ime.onImeInsets(insets.isVisible(WindowInsets.Type.ime()))
      viewport(v)?.let(session::onViewport)
      insets
    }
  }

  /**
   * The viewport as the embedded window sees it. Insets are read from the window (rootWindowInsets,
   * never the copy a parent may have offset) and turned into overlaps of this view's own bottom edge,
   * so the keyboard and the navigation bar are each counted once, from where the surface really ends.
   */
  private fun viewport(v: View): SurfaceViewport? {
    if (v.width <= 0 || v.height <= 0) return null
    val insets = v.rootWindowInsets
    val windowHeight = v.rootView.height
    val location = IntArray(2).also(v::getLocationInWindow)
    val bottom = location[1] + v.height
    val imeBottom = insets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
    val navBottom = insets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
    return SurfaceViewport(
      v.width, v.height, v.resources.displayMetrics.densityDpi,
      imeBottomPx = MinusOneInsets.overlap(imeBottom, windowHeight, bottom),
      navBottomPx = MinusOneInsets.overlap(navBottom, windowHeight, bottom),
    )
  }

  fun onCovered(value: Boolean) {
    if (covered == value) return
    covered = value
    onProgress(progress, settled)
  }

  /** The broker must wake while connecting, even while Compose still shows the native Feed. */
  fun onProgress(progress: Float, settled: Boolean = false) {
    this.settled = settled
    this.progress = progress
    updatePresentation()
    session.onProgress(progress, visible = !covered)
  }

  private fun updatePresentation() {
    val frame = MinusOneMotion.frame(progress, visible = live && !covered)
    surfaceView.alpha = frame.alpha
    reportHost()
    val visible = !frame.dormant
    if (visible == shellVisible) return
    shellVisible = visible
    ime.onShellVisible(visible)
    surfaceView.isFocusable = visible
    surfaceView.isFocusableInTouchMode = visible
    surfaceView.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
      else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
  }

  /**
   * Home's activity resumed or paused. Window focus cannot tell Home leaving apart from the
   * keyboard handoff to the embedded window, so app switches and screen lock arrive this way.
   */
  fun onHostActive(active: Boolean) {
    this.active = active
    ime.onHostActive(active)
    reportHost()
  }

  private fun reportHost() {
    RegionVisibility.present(surfaceView, current?.inputTransferToken, active, live, covered, progress, settled)
  }

  fun dispose() {
    ime.onSurfaceLost()
    session.stop()
    dropSurface()
    surfaceView.removeOnLayoutChangeListener(layoutListener)
  }

  private fun showSurface(pkg: SurfaceControlViewHost.SurfacePackage): Boolean {
    val old = current
    try {
      surfaceView.setChildSurfacePackage(pkg)
    } catch (failure: RuntimeException) {
      Log.w(TAG, "cannot attach surface package", failure)
      runCatching { pkg.release() }
      dropSurface()
      return false
    }
    current = pkg
    reportHost()
    old?.let { runCatching { it.release() } }
    return true
  }

  private fun dropSurface() {
    val old = current ?: return
    current = null
    reportHost()
    runCatching { surfaceView.clearChildSurfacePackage() }
    runCatching { old.release() }
  }

  private companion object { const val TAG = "TakuMinusOne" }
}

/**
 * The embedded surface's own layer, composed once per Home screen and never inside the pager.
 *
 * HorizontalPager drops pages more than beyondViewportPageCount away from the current one; a
 * SurfaceView on the -1 page would be detached on the second desktop page and lose its
 * SurfacePackage for good (white -1 page on the way back). Here it stays attached and only slides
 * with the -1 page ([MinusOneMotion.offsetFraction]). Home places it under the pager: the pager
 * keeps every touch on Home's window, while the SurfaceView, composited above the window
 * (setCompositionOrder), still shows on top and its embedded window takes its own touches.
 */
@Composable
fun MinusOneSurfaceLayer(
  host: MinusOneShellHost,
  pager: PagerState,
  feedPage: Int,
  bottomInset: Dp,
  covered: Boolean,
  rightInset: Dp,
) {
  SideEffect { host.onCovered(covered) }
  LaunchedEffect(host, pager, feedPage) {
    snapshotFlow {
      MinusOneMotion.progress(pager.currentPage, pager.currentPageOffsetFraction, feedPage) to
        (!pager.isScrollInProgress && pager.settledPage == feedPage)
    }.collect { (progress, settled) -> host.onProgress(progress, settled) }
  }
  DisposableEffect(host) { onDispose { host.onProgress(0f) } }
  val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
  AndroidView(
    factory = { host.surfaceView.also { (it.parent as? ViewGroup)?.removeView(it) } },
    // Alpha alone does not keep an embedded window from receiving touches. Move it a full page
    // away when covered, even when its own width is reduced to leave room for the bookmark.
    modifier = Modifier.fillMaxSize().padding(bottom = bottomInset)
      .graphicsLayer {
        val progress = MinusOneMotion.progress(pager.currentPage, pager.currentPageOffsetFraction, feedPage)
        val offset = MinusOneMotion.offsetFraction(progress, visible = host.live && !covered) * size.width
        translationX = if (rtl) -offset else offset
      }
      .absolutePadding(right = rightInset),
  )
}
