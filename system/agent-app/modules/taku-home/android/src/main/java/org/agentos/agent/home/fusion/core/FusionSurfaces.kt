// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.core

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager

/**
 * Red line R1 (contract §2.8): every Fusion surface that appears must name its cause, and only these pairs are legal.
 *
 * This file is the only Fusion source that adds a window or starts an Activity; `fusion/tools/redline_scan.py` fails
 * the build when any other file under the Fusion sources calls `addView(` or `startActivity`. Parts (FM-1 … FM-6)
 * call the entry points here instead, so none of them ever edits the scanner's allow list:
 *
 * - [addOverlayView]: a Fusion card / bar / wheel window, for a legal surface × cause pair.
 * - [addLineView]: the notch line and the lit line. They are not "surfaces": the admission table governs them.
 * - [addProbeView]: the notch's immersive probe, a 1 × 1 window that draws nothing.
 * - [removeOverlayView]: takes any of them away (no cause needed to remove).
 * - [startFusionActivity]: a Fusion Activity (the ask bar's overlay, a share card), for a legal pair.
 *
 * Each checks the pair before it touches the WindowManager or the Context; an illegal pair throws and shows nothing.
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

  /**
   * Runs [block] only for a legal pair; anything else throws. The guard the entry points below share. A part may use
   * it for a surface drawn inside an existing window (no new window, no Activity); for a window or an Activity it
   * calls the entry points, since an `addView(` / `startActivity` in its own file fails the R1 scan.
   */
  fun <T> show(surface: Surface, cause: Cause, block: () -> T): T {
    check(allowed(surface, cause)) { "FUSION_SURFACE_CAUSE: $surface may not appear for $cause" }
    return block()
  }

  /** Adds [view] as a Fusion window (`WindowManager.addView`) for a legal [surface] × [cause] pair. */
  fun addOverlayView(wm: WindowManager, view: View, params: WindowManager.LayoutParams, surface: Surface, cause: Cause) {
    show(surface, cause) { wm.addView(view, params) }
  }

  /**
   * Adds the notch line or the lit line (FM-1). Not a surface: whether it lights is the admission table's decision
   * (`fusion.notch.admission`), never a card's, so it takes no cause.
   */
  fun addLineView(wm: WindowManager, view: View, params: WindowManager.LayoutParams) {
    wm.addView(view, params)
  }

  /**
   * Adds the notch's immersive probe (FM-1, FusionNotchWindow): 1 × 1, alpha 0, not touchable, so nothing appears.
   * It exists only to receive the status bar's insets, which the line window above the status bar never gets.
   */
  fun addProbeView(wm: WindowManager, view: View, params: WindowManager.LayoutParams) {
    check(params.width <= 1 && params.height <= 1 && params.alpha == 0f) { "FUSION_PROBE: a probe draws nothing" }
    wm.addView(view, params)
  }

  /** Removes a window added by [addOverlayView], [addLineView] or [addProbeView]; a view that is not attached is ignored. */
  fun removeOverlayView(wm: WindowManager, view: View) {
    if (view.isAttachedToWindow) wm.removeViewImmediate(view)
  }

  /** Starts a Fusion Activity for a legal [surface] × [cause] pair. */
  fun startFusionActivity(context: Context, intent: Intent, surface: Surface, cause: Cause, options: Bundle? = null) {
    show(surface, cause) { context.startActivity(intent, options) }
  }
}
