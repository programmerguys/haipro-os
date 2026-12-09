package org.agentos.agent.bridge.shells

/**
 * Shell 5: the lock screen, on two tracks chosen by the display state.
 *
 * - Screen on and locked → **SURFACE**: a ReactSurface / GenUI surface on the keyguard, interactive.
 * - Dozing (AOD) or off → **LIVE_UPDATE**: an Android 16 Live Update (`Notification.ProgressStyle`,
 *   promoted ongoing), drawn by SystemUI with no app frames at all, which is what AOD allows.
 * - Unlocked, or nothing to show → **NONE** (the other shells take over).
 *
 * Switches are make-before-break so there is never an empty moment: waking up starts the surface first
 * and cancels the Live Update after; going to sleep posts the Live Update first and stops the surface
 * after. A surface that cannot start (no React host, the shell quarantined) degrades to the Live Update
 * instead of showing nothing.
 *
 * Hot cut: dozing, the shell is off screen, so the cut only stops a surface that is already stopped,
 * and the Live Update (SystemUI's, not ours) does not even flicker. On the locked screen the reload
 * restarts the surface in place.
 *
 * Main thread only.
 */
class LockscreenDualTrackShell(
  private val port: Port,
  private val host: () -> Any?,
  private val onVisible: (Boolean) -> Unit = {},
) : ShellSurface {
  enum class Display { ON_UNLOCKED, ON_LOCKED, DOZE, OFF }
  enum class Track { NONE, SURFACE, LIVE_UPDATE }

  /** What the lock screen shows, in the shape a Live Update can carry. */
  data class LiveContent(
    val title: String,
    val text: String,
    /** 0–100, or -1 for indeterminate / no progress. */
    val progress: Int = -1,
    /** Status-chip text (`setShortCriticalText`), ≤ 7 characters reads best. */
    val chip: String? = null,
  )

  interface Port {
    /** Starts the keyguard surface on the one host; false when it cannot (no React Native). */
    fun startSurface(): Boolean
    fun stopSurface()
    /** Posts or updates the Live Update. */
    fun postLiveUpdate(content: LiveContent)
    fun cancelLiveUpdate()
  }

  override val shell = OsShell.LOCKSCREEN
  override val reactHost: Any? get() = if (surfaceRunning) host() else null

  var display = Display.ON_UNLOCKED
    private set
  var track = Track.NONE
    private set
  var content: LiveContent? = null
    private set
  private var surfaceRunning = false
  private var liveUpdatePosted = false
  private var quarantined = false

  /** Screen state changed (ACTION_SCREEN_ON/OFF, keyguard shown/gone, doze). */
  fun onDisplay(next: Display) {
    if (next == display) return
    display = next
    apply()
  }

  /** The live content changed; null = nothing to show. */
  fun setContent(next: LiveContent?) {
    content = next
    val wasPosted = liveUpdatePosted
    apply()
    // Already up before this change: update it in place (a fresh post happened inside apply()).
    if (wasPosted && liveUpdatePosted && next != null) port.postLiveUpdate(next)
  }

  private fun wanted(): Track {
    if (content == null) return Track.NONE
    return when (display) {
      Display.ON_UNLOCKED -> Track.NONE
      Display.ON_LOCKED -> if (quarantined) Track.LIVE_UPDATE else Track.SURFACE
      Display.DOZE, Display.OFF -> Track.LIVE_UPDATE
    }
  }

  private fun apply() {
    var next = wanted()
    if (next == Track.SURFACE && !surfaceRunning) {
      surfaceRunning = port.startSurface()
      if (!surfaceRunning) next = Track.LIVE_UPDATE
    }
    // Make before break: the new track is up before the old one goes.
    if (next == Track.LIVE_UPDATE) {
      val c = content
      if (c != null && !liveUpdatePosted) { port.postLiveUpdate(c); liveUpdatePosted = true }
    }
    if (next != Track.SURFACE && surfaceRunning) { port.stopSurface(); surfaceRunning = false }
    if (next != Track.LIVE_UPDATE && liveUpdatePosted) { port.cancelLiveUpdate(); liveUpdatePosted = false }
    val wasVisible = track == Track.SURFACE
    track = next
    val visible = next == Track.SURFACE
    if (visible != wasVisible) onVisible(visible)
  }

  override fun detachForCut() {
    if (!surfaceRunning) return
    port.stopSurface()
    surfaceRunning = false
  }

  override fun remount() {
    if (surfaceRunning) { port.stopSurface(); surfaceRunning = false }
    apply()
  }

  override fun onQuarantined() {
    quarantined = true
    apply()
  }
}
