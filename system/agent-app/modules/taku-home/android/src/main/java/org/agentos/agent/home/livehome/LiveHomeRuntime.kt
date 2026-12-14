package org.agentos.agent.home.livehome

import android.content.Context
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File

/**
 * The process-wide meeting point of the `TakuHomeBridge` module (called from JavaScript) and the live
 * desktop's host on Home's screen. Both live in the app process; the module never holds the Activity.
 */
object LiveHomeRuntime {
  sealed interface Signal {
    /** `LiveHomeRoot` drew its first frame. */
    data object Ready : Signal
    data class CalendarHeight(val dp: Int) : Signal
    /** JavaScript asked for the golden desktop (button, error boundary). */
    data class Fallback(val reason: String) : Signal
  }

  private val _signals = MutableSharedFlow<Signal>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  val signals: SharedFlow<Signal> = _signals.asSharedFlow()

  @Volatile private var switch: LiveHomeSwitch? = null

  fun switch(context: Context): LiveHomeSwitch = switch ?: synchronized(this) {
    switch ?: LiveHomeSwitch(context.applicationContext.filesDir).also { switch = it }
  }

  fun layout(context: Context): LiveHomeLayoutStore = LiveHomeLayoutStore(File(context.applicationContext.filesDir, LiveHomeLayoutStore.FILE))

  fun calendarHeight(height: Int) {
    if (height > 0) _signals.tryEmit(Signal.CalendarHeight(height.coerceIn(72, 680)))
  }

  fun ready(context: Context) {
    switch(context).ready()
    _signals.tryEmit(Signal.Ready)
  }

  /**
   * The system tools' golden fallback (bridge/livehosts/LiveSlots.kt) already tripped this breaker (same file, same
   * shape); tell a running desktop to go native now instead of at its next mount.
   */
  private val goldenCloser: (String) -> Unit = { reason -> closeFromGolden(reason) }

  internal fun closeFromGolden(reason: String) {
    // Also when no desktop is listening right now: the next resume must not re-apply the live desktop's icons.
    LiveStatusBar.reset()
    _signals.tryEmit(Signal.Fallback(reason))
  }

  fun registerGoldenCloser() {
    org.agentos.agent.bridge.livehosts.LiveSlots.registerCloser(org.agentos.agent.bridge.livehosts.LiveSurfaceGate.HOME, goldenCloser)
  }

  /** Trips the breaker before telling the host, so the golden desktop also survives a restart. */
  fun fallback(context: Context, reason: String) {
    switch(context).trip("js:$reason")
    // The golden native desktop is light: its dark icons come back with it.
    LiveStatusBar.reset()
    _signals.tryEmit(Signal.Fallback(reason))
  }
}
