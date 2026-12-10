package org.agentos.agent.home.minusone

/** One frame of the -1 page shell: what the swipe position turns into. */
data class MinusOneFrame(
  /** 0 = page off-screen, 1 = page fully shown. */
  val progress: Float,
  /** Alpha of the blurred backdrop and of the embedded surface. */
  val alpha: Float,
  /** Always [MinusOneMotion.BLUR_RADIUS_PX]: the blur never follows the finger. */
  val blurRadiusPx: Float,
  /** Off-screen or hidden: the provider stops drawing the surface. */
  val dormant: Boolean,
)

/**
 * Swipe position → frame, kept free of Android so it can be pinned by unit tests.
 *
 * The 120 Hz budget is 8.33 ms per frame. Re-running a Gaussian blur with a new radius every
 * frame re-allocates the RenderEffect and re-samples the whole backdrop; the shell therefore
 * builds one blur at a constant 60 px and animates nothing but alpha, which the compositor
 * applies for free.
 */
object MinusOneMotion {
  const val BLUR_RADIUS_PX = 60f

  /**
   * Visibility of the feed page from the pager's continuous position.
   * [currentPage] + [offsetFraction] is the pager's position; the feed page sits at [feedPage].
   * Overscroll past the feed (position < feedPage) still reads as fully shown.
   */
  fun progress(currentPage: Int, offsetFraction: Float, feedPage: Int = 0): Float {
    val position = currentPage + offsetFraction - feedPage
    if (position.isNaN()) return 0f
    return (1f - position).coerceIn(0f, 1f)
  }

  /** Smoothstep: monotone, flat at both ends so the page eases in and settles without a pop. */
  fun alpha(progress: Float): Float {
    val p = sanitize(progress)
    return p * p * (3f - 2f * p)
  }

  fun dormant(progress: Float, visible: Boolean): Boolean = !visible || sanitize(progress) <= 0f

  fun frame(progress: Float, visible: Boolean = true): MinusOneFrame {
    val p = sanitize(progress)
    return MinusOneFrame(progress = p, alpha = if (visible) alpha(p) else 0f, blurRadiusPx = BLUR_RADIUS_PX, dormant = dormant(p, visible))
  }

  /**
   * Home's AI entry (bottom glass, sphere, page dots) on the way to the -1 page: the exact
   * complement of the page's own fade, so the conversation's composer takes the bottom edge over
   * from the entry instead of stacking on top of it. 1 on every desktop page, 0 on the -1 page.
   */
  fun entryAlpha(progress: Float): Float = 1f - alpha(progress)

  /**
   * Whether the AI entry still takes touches. It hands the bottom edge to the -1 page once the page
   * is more shown than not, so a settled -1 page never has a hidden entry under its composer.
   */
  fun entryInteractive(progress: Float): Boolean = sanitize(progress) < 0.5f

  /**
   * Where the -1 page's surface sits, in page widths from its settled place: 0 when the page is
   * fully shown, -1 when it is a whole page off to the start. The surface lives outside the pager
   * (MinusOneSurfaceLayer), so it follows the -1 page by this offset; on every desktop page it
   * rests one page away, exactly where the pager would have placed the -1 page.
   */
  fun offsetFraction(progress: Float): Float = sanitize(progress) - 1f

  private fun sanitize(progress: Float): Float = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
}
