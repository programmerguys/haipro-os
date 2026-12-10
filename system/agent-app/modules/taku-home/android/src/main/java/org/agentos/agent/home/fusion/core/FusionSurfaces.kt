// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

/**
 * Red line R1 (contract §2.8): every Fusion surface that appears must name its cause, and only these pairs are legal.
 * [show] is the single entry for every Fusion window and Activity; `fusion/tools/redline_scan.py` fails the build if
 * code under `home/fusion/` adds a window or starts an Activity anywhere else. The line and the lit line are not
 * "surfaces" here: the admission table governs them.
 */
object FusionSurfaces {
  enum class Surface { Hint, NeedsCard, ReplyCard, AskBar, DraftCard, SelectionBar, ShareCard, Wheel }

  enum class Cause { UserKey, UserTouch, UserSelectionMenu, UserShare, UserActionResult, TaskNeeds, TaskFailureOutsideChat }

  private val MATRIX: Map<Surface, Set<Cause>> = mapOf(
    Surface.Hint to setOf(Cause.UserActionResult, Cause.TaskFailureOutsideChat),
    Surface.NeedsCard to setOf(Cause.TaskNeeds),
    Surface.ReplyCard to setOf(Cause.UserTouch, Cause.UserKey, Cause.UserSelectionMenu, Cause.UserShare),
    Surface.AskBar to setOf(Cause.UserKey, Cause.UserTouch, Cause.UserSelectionMenu, Cause.UserShare),
    Surface.DraftCard to setOf(Cause.UserActionResult),
    Surface.SelectionBar to setOf(Cause.UserSelectionMenu),
    Surface.ShareCard to setOf(Cause.UserShare),
    Surface.Wheel to setOf(Cause.UserTouch),
  )

  fun allowed(surface: Surface, cause: Cause): Boolean = MATRIX[surface]?.contains(cause) == true

  /** Runs [block] (which adds the window or starts the Activity) only for a legal pair; anything else throws. */
  fun <T> show(surface: Surface, cause: Cause, block: () -> T): T {
    check(allowed(surface, cause)) { "FUSION_SURFACE_CAUSE: $surface may not appear for $cause" }
    return block()
  }
}
