// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

/**
 * When the notch counts the screen as immersive full screen (a video, a game: the foreground app hid the status bar),
 * from the insets of a window that can see the status bar. Pure, so the JVM tests pin it.
 *
 * Which window reads them matters. WindowManager gives a window only the insets sources of the windows layered above
 * it (`DisplayContent.updateAboveInsetsState`). The line window is a trusted `TYPE_SYSTEM_OVERLAY`, layered above the
 * status bar, so its insets never hold a status-bar source at all, and "status bar not visible" was true on every
 * screen: the running line never drew (Pixel 9 release round). [FusionNotchWindow] therefore reads them from a 1 × 1
 * invisible probe window layered below the status bar, and this rule refuses to call a reading without a status-bar
 * source immersive: not knowing draws the line (a 2 dp line over a game for a moment is the smaller fault; never
 * drawing it is the one the round found).
 */
internal object NotchImmersive {
  /**
   * [statusBarTop] is the window's status-bar inset ignoring visibility (0 when no status-bar source reached it, or
   * the window does not overlap the bar); [statusBarVisible] is `WindowInsets.isVisible(statusBars())`.
   */
  fun hidden(statusBarTop: Int, statusBarVisible: Boolean): Boolean = statusBarTop > 0 && !statusBarVisible
}
