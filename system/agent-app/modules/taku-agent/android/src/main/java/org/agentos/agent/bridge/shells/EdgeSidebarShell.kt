package org.agentos.agent.bridge.shells

/**
 * Shell 3: the global agent sidebar that slides in from a screen edge, over any app.
 *
 * The slide itself is native (no JS on the drag path, so a hot cut or a busy JS thread never makes it
 * stutter); the sidebar's content is a ReactSurface of the one host, started on first reveal.
 *
 * Isolation rules, the reason this is its own controller:
 * - **Gestures.** It claims a touch only when it starts inside the edge strip while closed, or anywhere
 *   on the panel while open. Everything else is never seen (the window's touchable region is the strip
 *   or the panel, not the screen), so the app underneath and Home's own pager keep their gestures.
 * - **Focus.** The window is not focusable unless fully open: while closed or being dragged the app
 *   below keeps input focus and its keyboard; once open the sidebar takes focus (its text field can
 *   raise the IME) and a touch outside closes it instead of leaking through.
 * - **Hot cut.** Closed at a cut → its surface is stopped and recreated on the next reveal. Open → the
 *   reload restarts it in place; the native frame and the drag stay.
 *
 * Main thread only.
 */
class EdgeSidebarShell(
  private val port: Port,
  private val host: () -> Any?,
  private val config: Config = Config(),
  /** On/off-screen flips, for the pool ([FiveShellSurfacePool.setVisible]). */
  private val onVisible: (Boolean) -> Unit = {},
) : ShellSurface {
  enum class Side { LEFT, RIGHT }
  enum class State { CLOSED, DRAGGING, OPEN }

  data class Config(
    val side: Side = Side.RIGHT,
    val screenWidthPx: Int = 1080,
    val edgeWidthPx: Int = 24,
    val panelWidthPx: Int = 864,
    /** Released past this fraction of the panel, it opens. */
    val openFraction: Float = 0.4f,
    /** A fling faster than this (px/s, toward open or closed) decides regardless of position. */
    val flingPxPerSec: Float = 1200f,
  )

  /** What the overlay window should be now. */
  data class WindowSpec(
    /** Without it the window gets FLAG_NOT_FOCUSABLE: the app below keeps focus and its IME. */
    val focusable: Boolean,
    /** Width of the touchable region from the edge: the strip when closed, the panel otherwise. */
    val touchableWidthPx: Int,
    /** Open: touches outside the panel arrive as ACTION_OUTSIDE (and close it) instead of passing through. */
    val watchOutside: Boolean,
  )

  interface Port {
    fun applyWindow(spec: WindowSpec)
    /** 0 = closed, 1 = fully open; drawn natively. */
    fun setProgress(progress: Float)
    /** Starts the sidebar's ReactSurface on the one host; false when React Native is unavailable. */
    fun startReact(): Boolean
    fun stopReact()
    /** Quarantined: show the native placeholder instead of React content. */
    fun showPlaceholder()
  }

  override val shell = OsShell.EDGE_SIDEBAR
  override val reactHost: Any? get() = if (reactRunning) host() else null

  var state = State.CLOSED
    private set
  var progress = 0f
    private set
  private var downX = 0f
  private var startProgress = 0f
  private var reactRunning = false
  /** The running surface was started after the last cut detached it, so it is already current. */
  private var freshSinceDetach = true
  private var quarantined = false
  private var visible = false

  init { port.applyWindow(windowSpec()) }

  fun windowSpec(): WindowSpec = when (state) {
    State.CLOSED -> WindowSpec(focusable = false, touchableWidthPx = config.edgeWidthPx, watchOutside = false)
    State.DRAGGING -> WindowSpec(focusable = false, touchableWidthPx = config.panelWidthPx, watchOutside = false)
    State.OPEN -> WindowSpec(focusable = true, touchableWidthPx = config.panelWidthPx, watchOutside = true)
  }

  /** Distance of [x] from the sidebar's edge. */
  private fun fromEdge(x: Float): Float = if (config.side == Side.RIGHT) config.screenWidthPx - x else x

  /** ACTION_DOWN at [x]; true when the sidebar takes this gesture. */
  fun onDown(x: Float): Boolean {
    val d = fromEdge(x)
    val claim = when (state) {
      State.CLOSED -> d in 0f..config.edgeWidthPx.toFloat()
      State.OPEN -> d in 0f..config.panelWidthPx.toFloat()
      State.DRAGGING -> false
    }
    if (!claim) return false
    downX = x
    startProgress = progress
    enter(State.DRAGGING)
    return true
  }

  fun onMove(x: Float) {
    if (state != State.DRAGGING) return
    // Moving away from the edge opens; toward it closes.
    val delta = fromEdge(x) - fromEdge(downX)
    show((startProgress + delta / config.panelWidthPx).coerceIn(0f, 1f))
  }

  /** ACTION_UP / CANCEL; [velocityX] in px/s, screen coordinates. */
  fun onUp(velocityX: Float) {
    if (state != State.DRAGGING) return
    val towardOpen = if (config.side == Side.RIGHT) -velocityX else velocityX
    val open = when {
      towardOpen > config.flingPxPerSec -> true
      towardOpen < -config.flingPxPerSec -> false
      else -> progress >= config.openFraction
    }
    if (open) open() else close()
  }

  /** A touch outside the open panel (ACTION_OUTSIDE), Back, or an agent request. */
  fun close() {
    show(0f)
    enter(State.CLOSED)
  }

  fun open() {
    show(1f)
    enter(State.OPEN)
  }

  private fun enter(next: State) {
    if (state == next) return
    state = next
    port.applyWindow(windowSpec())
  }

  private fun show(next: Float) {
    if (next == progress) return
    progress = next
    port.setProgress(next)
    val nowVisible = next > 0f
    if (nowVisible && !reactRunning && !quarantined) start()
    if (nowVisible != visible) { visible = nowVisible; onVisible(nowVisible) }
  }

  private fun start() {
    reactRunning = port.startReact()
    if (reactRunning) freshSinceDetach = true
  }

  override fun detachForCut() {
    freshSinceDetach = false
    if (!reactRunning) return
    port.stopReact()
    reactRunning = false
  }

  /** Woken stale: a surface the reveal already started on the new bundle is kept, anything older is rebuilt. */
  override fun remount() {
    if (reactRunning && freshSinceDetach) return
    if (reactRunning) { port.stopReact(); reactRunning = false }
    if (progress > 0f && !quarantined) start()
  }

  override fun onQuarantined() {
    quarantined = true
    if (reactRunning) { port.stopReact(); reactRunning = false }
    port.showPlaceholder()
  }
}
