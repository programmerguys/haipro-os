package org.agentos.agent.home.assistant

internal object ScreenAccess {
  private const val SYSTEM_UI = "com.android.systemui"

  /** The user opened Android's Settings to the session. Granting permissions and installing apps stay with the user. */
  fun protectedWindow(pkg: String?) = pkg.isNullOrBlank() || pkg == "android" || pkg == SYSTEM_UI ||
    pkg.endsWith(".permissioncontroller") || pkg.endsWith(".packageinstaller")

  fun allowed(owner: String, active: String?, unlocked: Boolean, blocked: Boolean) =
    owner.isNotEmpty() && owner == active && unlocked && !blocked

  /** UNKNOWN withholds the screen until the owner is known. Only PROTECTED interrupts a session. */
  enum class Front { CLEAR, PROTECTED, UNKNOWN }

  /**
   * The window in front is the one holding input focus, not the one that last sent an event.
   *
   * A window-state event only says that a window of some package changed. SystemUI draws Android's
   * microphone dot in an overlay that appears seconds after our own session opens the microphone
   * and never takes focus. Judging by the event's package made every voice session pause itself.
   * The shade, the power menu, permission dialogs and Settings all take focus.
   */
  class Foreground {
    private var focused: Int? = null
    // Window ids are never reused, so a remembered owner cannot describe another window.
    private val owners = LinkedHashMap<Int, String>(16, .75f, true)

    fun opened(window: Int, pkg: String?) {
      owners[window] = pkg.orEmpty()
      if (owners.size > 64) owners.remove(owners.keys.first())
    }

    /** Null while focus moves between windows, which keeps the last answer. True if it moved. */
    fun focus(window: Int?): Boolean {
      if (window == null || window == focused) return false
      focused = window
      return true
    }

    fun front(): Front {
      val owner = owners[focused ?: return Front.UNKNOWN] ?: return Front.UNKNOWN
      return if (protectedWindow(owner)) Front.PROTECTED else Front.CLEAR
    }

    fun systemUi() = focused?.let(owners::get) == SYSTEM_UI

    fun permissionDialog() = focused?.let(owners::get)?.endsWith(".permissioncontroller") == true
  }

  /** [number]: see [org.agentos.agent.live.control.FrameFence]. */
  data class Frame(val number: Long, val width: Int, val height: Int, val deliveredAt: Long) {
    /** [window]: the first number since another window came to the front. */
    fun current(window: Long, w: Int, h: Int, now: Long) =
      number >= window && w == width && h == height && now - deliveredAt in 0L..2000L
  }
}
