package org.agentos.agent.home.assistant

/**
 * What a system invocation (long-press of the side key) knows about the user's screen at the wake moment, decided
 * without Android so the rules test on the JVM. [SystemAssistantSession] gathers the inputs; the gateway
 * (`AssistantInvocationCapture`) applies the same rules again and has the last word.
 *
 * - **The app.** The first app in front that is not Taku's own: Android lists the foreground activities when the
 *   session is prepared (before the overlay opens), the page read later names its activity. The overlay or Home
 *   on top (a second invocation over an open overlay) never counts as where the user was.
 * - **The silent fallback.** When Android hands over no screenshot, the gateway may take one Display-0 capture of
 *   the wake moment, but only for a side-key press that granted the one-shot screenshot, with a known app, after
 *   the page was read and showed no protected (`FLAG_SECURE`, `isAssistBlocked`) window. Without the page there is
 *   no evidence the window is not protected, so there is no fallback.
 * - **What Home reports.** A protected window (`flag_secure`), or a fallback the overlay overtook (`unavailable`):
 *   the gateway then keeps no image at all.
 */
internal object InvocationContext {
  private val SELF = setOf("org.agentos.agent", "org.agentos.assistant")

  /** [component] (`pkg/.Activity`) when it names another app; null for Taku's own windows or nothing. */
  fun real(component: String?): String? {
    val value = component?.trim().orEmpty()
    val pkg = value.substringBefore('/')
    return if (value.isEmpty() || pkg.isEmpty() || pkg in SELF || value.length > 512) null else value
  }

  /** The first of [components] (in Android's order, top first) that names another app. */
  fun foreground(components: List<String?>?): String? = components.orEmpty().firstNotNullOfOrNull(::real)

  /**
   * Whether to ask the gateway for its own capture of Display 0 before the overlay opens. [screenshotRequested]:
   * Android was asked for one (`SHOW_WITH_SCREENSHOT`); [screenshotReceived] / [hasBitmap]: what it delivered.
   */
  fun wantsFallback(
    autoScreenshot: Boolean,
    foreground: String?,
    screenshotRequested: Boolean,
    screenshotReceived: Boolean,
    hasBitmap: Boolean,
    assistReceived: Boolean,
    assistBlocked: Boolean,
  ): Boolean = autoScreenshot && real(foreground) != null && assistReceived && !assistBlocked && !hasBitmap &&
    (!screenshotRequested || screenshotReceived)

  const val SKIP_SECURE = "flag_secure"
  const val SKIP_UNAVAILABLE = "unavailable"

  /** What `receive` reports as `skip`, or null: a protected window always; a fallback the overlay overtook. */
  fun clientSkip(assistBlocked: Boolean, fallbackAbandoned: Boolean): String? = when {
    assistBlocked -> SKIP_SECURE
    fallbackAbandoned -> SKIP_UNAVAILABLE
    else -> null
  }
}
