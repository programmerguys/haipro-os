package org.agentos.agent.home.minusone

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.pager.PagerState
import org.agentos.agent.home.R
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import java.io.File

/**
 * Opt-in switch for the embedded -1 page. Off (the default), the -1 page stays the native Feed and
 * nothing in this package runs. On a development build: `adb shell run-as org.agentos.agent touch
 * files/minus_one_surface`, then restart Home; delete the file to switch back.
 */
object MinusOneSurfaceFlag {
  const val FILE = "minus_one_surface"
  fun enabled(context: Context): Boolean =
    Build.VERSION.SDK_INT >= TakuSurfaceBrokerWire.MIN_SDK && runCatching { File(context.filesDir, FILE).exists() }.getOrDefault(false)
}

/**
 * Owns the -1 page's native host: one SurfaceView that carries the broker's SurfacePackage, the
 * connection state machine and the keyboard focus proxy. It lives as long as Home's screen, not as
 * long as the pager page, so paging away and back re-parents the same surface instead of
 * rebuilding the React surface.
 */
class MinusOneShellHost(context: Context) {
  val surfaceView: SurfaceView = SurfaceView(context).apply {
    // Composited above Home's window: a SurfaceView behind the window punches a transparent hole
    // through whatever Compose drew there, which would erase the blurred backdrop. Above the
    // window its own alpha fades it in over the blur. The shell keeps it out of the AI entry strip.
    setCompositionOrder(1)
    isFocusable = true
    isFocusableInTouchMode = true
  }

  /** Compose reads this: false shows the lightweight placeholder. */
  var live by mutableStateOf(false)
    private set
  var unavailable by mutableStateOf(false)
    private set

  private val main = Handler(Looper.getMainLooper())
  private var current: SurfaceControlViewHost.SurfacePackage? = null
  private var shellVisible = false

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
        showSurface(surfacePackage)
        session.onSurface(sessionId)
      }
      override fun onError(code: Int) { dropSurface(); session.onError(code) }
      override fun onImeRequest(show: Boolean) = ime.onRemoteImeRequest(show)
    },
  )

  val session: MinusOneShellSession = MinusOneShellSession(
    broker = client,
    scheduler = { delay, block -> val r = Runnable(block); main.postDelayed(r, delay); { main.removeCallbacks(r) } },
    onPhase = { phase ->
      live = phase == MinusOneShellSession.Phase.LIVE
      unavailable = phase == MinusOneShellSession.Phase.UNAVAILABLE
      if (phase != MinusOneShellSession.Phase.LIVE) ime.onSurfaceLost()
      Log.i(TAG, "phase=$phase error=${session.lastError}")
    },
  )

  private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { ime.onHostWindowFocus(it) }
  private val layoutListener = View.OnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
    val viewport = SurfaceViewport(r - l, b - t, v.resources.displayMetrics.densityDpi, imeBottom)
    if (v.isAttachedToWindow) session.start(viewport)
  }
  private var imeBottom = 0

  init {
    surfaceView.addOnLayoutChangeListener(layoutListener)
    surfaceView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
      override fun onViewAttachedToWindow(v: View) {
        v.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        // The listener only reports future changes; re-read the current focus (detach set it false).
        ime.onHostAttached(v.hasWindowFocus())
        if (v.width > 0 && v.height > 0) session.start(SurfaceViewport(v.width, v.height, v.resources.displayMetrics.densityDpi, imeBottom))
      }
      override fun onViewDetachedFromWindow(v: View) {
        v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
        ime.onHostDetached()
      }
    })
    surfaceView.setOnApplyWindowInsetsListener { v, insets ->
      val imeVisible = insets.isVisible(WindowInsets.Type.ime())
      imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
      ime.onImeInsets(imeVisible)
      if (v.width > 0 && v.height > 0) session.onViewport(SurfaceViewport(v.width, v.height, v.resources.displayMetrics.densityDpi, imeBottom))
      insets
    }
  }

  /** Every swipe frame: alpha on the SurfaceView (compositor-only) and, on flips, dormancy. */
  fun onProgress(progress: Float) {
    val frame = MinusOneMotion.frame(progress)
    surfaceView.alpha = frame.alpha
    val visible = !frame.dormant
    if (visible != shellVisible) { shellVisible = visible; ime.onShellVisible(visible) }
    session.onProgress(frame.progress)
  }

  /**
   * Home's activity resumed or paused. Window focus cannot tell Home leaving apart from the
   * keyboard handoff to the embedded window, so app switches and screen lock arrive this way.
   */
  fun onHostActive(active: Boolean) = ime.onHostActive(active)

  fun dispose() {
    ime.onSurfaceLost()
    session.stop()
    dropSurface()
    surfaceView.removeOnLayoutChangeListener(layoutListener)
  }

  private fun showSurface(pkg: SurfaceControlViewHost.SurfacePackage) {
    val old = current
    current = pkg
    runCatching { surfaceView.setChildSurfacePackage(pkg) }.onFailure { Log.w(TAG, "cannot attach surface package", it) }
    old?.let { runCatching { it.release() } }
  }

  private fun dropSurface() {
    val old = current ?: return
    current = null
    runCatching { surfaceView.clearChildSurfacePackage() }
    runCatching { old.release() }
  }

  private companion object { const val TAG = "TakuMinusOne" }
}

/**
 * The -1 page when the embedded surface is switched on: a wallpaper blurred once at a constant
 * 60 px, the SurfaceView with the hot core's `MinusOneFeed`, and a light placeholder while the
 * broker is connecting or recovering. The swipe animates alpha only; the blur effect object is
 * created once per composition and never rebuilt per frame.
 */
@Composable
fun MinusOneSurfaceShell(host: MinusOneShellHost, pager: PagerState, feedPage: Int, backdrop: Backdrop?, topInset: Dp, bottomInset: Dp) {
  val blur = remember { constantBlur() }
  LaunchedEffect(host, pager) {
    snapshotFlow { MinusOneMotion.progress(pager.currentPage, pager.currentPageOffsetFraction, feedPage) }
      .collect { host.onProgress(it) }
  }
  // A jump straight to a far page can drop this page before a progress-0 frame is collected.
  DisposableEffect(host) { onDispose { host.onProgress(0f) } }
  val canvas = TakuTheme.colors.canvas
  Box(Modifier.fillMaxSize()) {
    Box(
      Modifier
        .fillMaxSize()
        .graphicsLayer {
          // Read in the draw phase: the swipe re-runs this block only, never composition.
          renderEffect = blur
          alpha = MinusOneMotion.alpha(MinusOneMotion.progress(pager.currentPage, pager.currentPageOffsetFraction, feedPage))
        }
        .drawBehind {
          if (backdrop != null) drawImage(backdrop.sharp, dstSize = IntSize(size.width.toInt(), size.height.toInt())) else drawRect(canvas)
        },
    )
    AndroidView(
      factory = { host.surfaceView.also { (it.parent as? ViewGroup)?.removeView(it) } },
      // The surface sits above the window, so it stops short of the AI entry and bottom glass.
      modifier = Modifier.fillMaxSize().padding(bottom = bottomInset),
    )
    if (!host.live) {
      BasicText(
        text = stringResource(if (host.unavailable) R.string.minus_one_unavailable else R.string.minus_one_connecting),
        style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.textSecondary),
        modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset + TakuSpacing.lg),
      )
    }
  }
}

private fun constantBlur(): RenderEffect? =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) BlurEffect(MinusOneMotion.BLUR_RADIUS_PX, MinusOneMotion.BLUR_RADIUS_PX, TileMode.Clamp) else null

