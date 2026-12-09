package org.agentos.agent.home.minusone

/**
 * System bars and keyboard measured against the -1 page's SurfaceView, kept free of Android so unit
 * tests pin it.
 *
 * Window insets count from the window's bottom edge. The SurfaceView runs edge to edge, so today the
 * two edges coincide, but the overlap is still measured against the view's own bottom: a view that
 * stops short of the window bottom by `gap` px is overlapped by `inset - gap` px, never by the whole
 * inset. Sending the raw inset for a view lifted off the bottom is what once floated the chat's
 * composer a whole AI-entry strip above the keyboard.
 */
object MinusOneInsets {
  /** How many px of a window-bottom inset of [insetBottomPx] cover a view whose bottom is at [viewBottomPx] in a [windowHeightPx] window. */
  fun overlap(insetBottomPx: Int, windowHeightPx: Int, viewBottomPx: Int): Int {
    if (insetBottomPx <= 0 || windowHeightPx <= 0) return 0
    val gap = (windowHeightPx - viewBottomPx).coerceAtLeast(0)
    return (insetBottomPx - gap).coerceAtLeast(0)
  }
}
