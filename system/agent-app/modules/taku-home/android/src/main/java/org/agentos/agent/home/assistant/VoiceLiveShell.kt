package org.agentos.agent.home.assistant

import org.agentos.agent.bridge.shells.OsShell
import org.agentos.agent.home.VoiceHotCut
import org.agentos.agent.bridge.shells.ShellSurface

/**
 * Shell 4: the live shell a long press of the power key opens (`VoiceInteractionService` →
 * [SystemAssistantSession]). It may show a React surface of the one host; the call itself never lives
 * in it: capture, playback and the provider session are in the audio engine process, owned by native
 * Live Talk.
 *
 * Hot-cut rules, so a cut never hangs up:
 * - at every cut while a call is up, the controller arms [AudioIoShim] natively too. The JS participant
 *   already arms it in its barrier turn (src/native/voiceHotCut.ts); the native arm covers a bundle
 *   without that participant, or one whose barrier answer never reached JS. Arming twice only extends
 *   the same window;
 * - an abandoned cut (barrier refused, promotion failed, rollback) disarms when this controller armed:
 *   no reload follows, so nobody needs the hold (JS disarms on the same refusal);
 * - off screen at a cut its surface is stopped, and created fresh on the next show;
 * - quarantined, it drops React and shows the native call bar: the call goes on.
 *
 * Main thread only.
 */
internal class VoiceLiveShell(
  private val port: Port,
  private val shim: AudioIoShim,
  private val callActive: () -> Boolean,
  private val host: () -> Any?,
  private val onVisible: (Boolean) -> Unit = {},
) : ShellSurface {
  interface Port {
    /** Starts the live shell's React surface; false when there is none (native UI only). */
    fun startSurface(): Boolean
    fun stopSurface()
    /** Native fallback that keeps a running call reachable. */
    fun showNativeCallBar()
  }

  override val shell = OsShell.VOICE_LIVE
  override val reactHost: Any? get() = if (surfaceRunning) host() else null

  var shown = false
    private set
  /** Arms made by this controller (not by JS) for the cut in flight. */
  var armedByShell = false
    private set
  private var surfaceRunning = false
  /** The running surface was started after the last cut detached it, so it is already current. */
  private var freshSinceDetach = true
  private var quarantined = false

  /** The session is shown (power key long press, `cmd voiceinteraction show`, nav gesture). */
  fun onShow() {
    if (shown) return
    shown = true
    if (!quarantined && !surfaceRunning) start()
    if (quarantined && callActive()) port.showNativeCallBar()
    onVisible(true)
  }

  fun onHide() {
    if (!shown) return
    shown = false
    onVisible(false)
  }

  override fun onCutStarted(visible: Boolean) {
    if (!callActive()) return
    shim.arm()
    armedByShell = true
  }

  override fun onCutCompleted() { armedByShell = false }

  override fun onCutAborted() {
    if (!armedByShell) return
    armedByShell = false
    shim.disarm()
  }

  private fun start() {
    surfaceRunning = port.startSurface()
    if (surfaceRunning) freshSinceDetach = true
  }

  override fun detachForCut() {
    freshSinceDetach = false
    if (!surfaceRunning) return
    port.stopSurface()
    surfaceRunning = false
  }

  /** Woken stale: a surface the show already started on the new bundle is kept, anything older is rebuilt. */
  override fun remount() {
    if (surfaceRunning && freshSinceDetach) return
    if (surfaceRunning) { port.stopSurface(); surfaceRunning = false }
    if (shown && !quarantined) start()
  }

  override fun onQuarantined() {
    quarantined = true
    if (surfaceRunning) { port.stopSurface(); surfaceRunning = false }
    if (callActive()) port.showNativeCallBar()
  }
}

/**
 * Process-wide Shell 4, created on first use when `files/five_shell_pool` and `files/shell_voice_live`
 * exist; null (and the session unchanged) otherwise. Today the live shell's UI is the native assistant
 * overlay, so the port has no React surface: the shell joins the pool for the cut's audio rule and for
 * visibility. A React live surface plugs into [Port.startSurface] without touching the rules.
 */
internal object VoiceLiveShells {
  @Volatile private var created: VoiceLiveShell? = null

  fun get(context: android.content.Context): VoiceLiveShell? {
    created?.let { return it }
    val pool = org.agentos.agent.bridge.shells.FiveShells.poolFor(context, OsShell.VOICE_LIVE) ?: return null
    val app = context.applicationContext
    synchronized(this) {
      created?.let { return it }
      val shell = VoiceLiveShell(
        port = object : VoiceLiveShell.Port {
          override fun startSurface() = false
          override fun stopSurface() {}
          // The running call already has its island and notification; nothing extra to raise.
          override fun showNativeCallBar() {}
        },
        shim = VoiceHotCut.shim,
        callActive = { AssistantSession.get(app).liveState.value != null },
        host = { (app as? com.facebook.react.ReactApplication)?.reactHost },
        onVisible = { visible -> pool.setVisible(OsShell.VOICE_LIVE, visible) },
      )
      pool.register(shell, visible = false)
      created = shell
      return shell
    }
  }
}
