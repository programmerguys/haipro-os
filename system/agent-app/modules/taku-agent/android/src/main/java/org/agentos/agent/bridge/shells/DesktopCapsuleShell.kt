package org.agentos.agent.bridge.shells

/**
 * Shell 2: the live capsule on the desktop, with two tracks for the same content.
 *
 * - **L1** — a `haipro.genui-ast/1` tree rendered natively (`GenUiNativeRenderer`): no JS, a commit is
 *   ~10–12 ms end to end, and it does not care that the JS runtime is being swapped.
 * - **L2** — a ReactSurface of the one host, for anything L1 primitives cannot express.
 *
 * The content says which it wants ([prefer]); the controller decides what is actually shown, and uses
 * the L1 track as a bridge across a hot cut: a visible capsule on L2 that also has an L1 frame shows L1
 * while the reload restarts its React surface, then returns to L2 on the new bundle's first frame, so
 * the capsule never blanks. Off screen at a cut, the React surface is stopped (cheap), and started fresh
 * when the capsule is shown again. Quarantined, it stays on L1 (or empty) and never touches React.
 *
 * Main thread only (the pool dispatches there).
 */
class DesktopCapsuleShell(
  private val port: Port,
  private val host: () -> Any?,
) : ShellSurface {
  enum class Track { NONE, L1_GENUI, L2_REACT }

  /** The Android side (Taku Home's capsule view); every method is cheap and non-blocking. */
  interface Port {
    /** An L1 frame exists for the capsule's GenUI surface id. */
    fun hasGenUiFrame(): Boolean
    fun showGenUi()
    fun hideGenUi()
    /** Starts (or re-shows) the capsule's ReactSurface; false when React Native is unavailable. */
    fun startReact(): Boolean
    /** Stops the ReactSurface (detached from the host; the next start creates it fresh). */
    fun stopReact()
  }

  override val shell = OsShell.DESKTOP_CAPSULE
  override val reactHost: Any? get() = if (reactRunning) host() else null

  var preferred: Track = Track.L1_GENUI
    private set
  var shown: Track = Track.NONE
    private set
  /** L1 is covering a restarting L2 surface during a cut. */
  var bridging = false
    private set
  private var reactRunning = false
  private var quarantined = false

  /** The content asks for a track (an L1 frame arrived, or the card needs React). */
  fun prefer(track: Track) {
    preferred = track
    if (!bridging) apply()
  }

  /** A new L1 frame was committed: show it if L1 is the track, or if nothing else is shown. */
  fun onGenUiFrame() { if (!bridging && (preferred == Track.L1_GENUI || shown == Track.NONE)) apply() }

  private fun apply() {
    if (preferred == Track.L2_REACT && !quarantined && (reactRunning || port.startReact())) {
      reactRunning = true
      if (shown == Track.L1_GENUI) port.hideGenUi()
      shown = Track.L2_REACT
      return
    }
    if (reactRunning && preferred != Track.L2_REACT) { port.stopReact(); reactRunning = false }
    if (port.hasGenUiFrame()) {
      if (shown != Track.L1_GENUI) port.showGenUi()
      shown = Track.L1_GENUI
    } else {
      if (shown == Track.L1_GENUI) port.hideGenUi()
      shown = Track.NONE
    }
  }

  override fun detachForCut() {
    if (!reactRunning) return
    // Off screen: no bridge needed; the surface is rebuilt on the next wake.
    port.stopReact()
    reactRunning = false
  }

  override fun remount() {
    bridging = false
    apply()
  }

  override fun onCutStarted(visible: Boolean) {
    if (!visible || shown != Track.L2_REACT || !port.hasGenUiFrame()) return
    port.showGenUi()
    bridging = true
  }

  override fun onCutCompleted() = endBridge()
  override fun onCutAborted() = endBridge()

  private fun endBridge() {
    if (!bridging) return
    bridging = false
    if (shown == Track.L2_REACT) port.hideGenUi()
    apply()
  }

  override fun onQuarantined() {
    quarantined = true
    bridging = false
    if (reactRunning) { port.stopReact(); reactRunning = false }
    shown = Track.NONE
    apply()
  }
}
