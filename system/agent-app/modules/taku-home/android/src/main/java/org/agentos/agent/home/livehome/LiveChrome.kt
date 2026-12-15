package org.agentos.agent.home.livehome

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs

/**
 * The stock bottom edge over the live desktop (`TakuHomeBridge.setChromeHidden`): Home's AI entry strip, i.e. the
 * glass arc with its light fade, its hint and the page dots (ui/AssistantEntry.kt). A full-screen dark live desktop
 * (a wallpaper feed) asks for it to go; the default, and every way back to the native desktop, keeps it.
 *
 * Process-wide and in memory, like [LiveStatusBar], with one more rule: a React tree's request outlives it only until
 * the next tree has drawn. A hot cut, a rollback reload or a new surface marks the request [LiveChromeState.stale]; the
 * new tree asks again on mount if it wants the full screen, and if it has not by its first frame the edge comes back
 * ([settle]). The edge never flashes in mid-cut for a tree that keeps asking, and never stays hidden for one that
 * stopped asking.
 */
object LiveChrome {
  private val state = LiveChromeState { hidden -> bottomHidden = hidden }

  /** Compose reads it (HomeScreen): true hides the AI entry strip while the live desktop page is on screen. */
  var bottomHidden by mutableStateOf(false)
    private set

  /** JavaScript asked (any thread). */
  fun request(hidden: Boolean) = state.request(hidden)

  /** A new React tree is coming (hot cut, rollback, new surface): the current request lasts until it draws. */
  fun markStale() = state.markStale()

  /** The new tree drew (or gave up): a request it did not repeat ends here. */
  fun settle() = state.settle()

  /** Back to the stock edge: every path that leaves the golden desktop on screen (see [LiveStatusBar.reset]). */
  fun reset() = state.reset()

  /**
   * 0 with the edge fully drawn, 1 fully hidden. Hidden only on [homePage] and faded in as the pager leaves it, so the
   * native app pages beside the live desktop always keep their dots and entry. Pure.
   */
  fun hiddenProgress(hidden: Boolean, page: Int, offsetFraction: Float, homePage: Int): Float =
    if (!hidden) 0f else (1f - abs(page + offsetFraction - homePage)).coerceIn(0f, 1f)

  /** The strip stops taking touches once it is mostly hidden: the live desktop owns the bottom edge then. Pure. */
  fun interactive(hiddenProgress: Float): Boolean = hiddenProgress < 0.5f
}

/** [LiveChrome]'s rules without Compose; [publish] hears every change of the effective value. */
internal class LiveChromeState(private val publish: (Boolean) -> Unit = {}) {
  var hidden = false
    private set
  var stale = false
    private set

  @Synchronized fun request(value: Boolean) {
    stale = false
    set(value)
  }

  @Synchronized fun markStale() {
    if (hidden) stale = true
  }

  @Synchronized fun settle() {
    if (stale) reset()
  }

  @Synchronized fun reset() {
    stale = false
    set(false)
  }

  private fun set(value: Boolean) {
    if (hidden == value) return
    hidden = value
    publish(value)
  }
}
