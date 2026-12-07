package org.agentos.agent.home.ui

/**
 * What the bottom AI entry does, kept free of Android so it is host-testable.
 *
 * The entry used to need a double tap before anything happened (a single tap only toggled the
 * hint), so the desktop had no obvious way into the conversation. Now:
 * - a tap on the Taku capsule opens TAKU's chat at once;
 * - a tap elsewhere on the arc opens the chat once the double-tap window has passed;
 * - a double tap still opens the composer over Home, and press-and-hold still talks.
 */
internal object HomeChatEntry {
  enum class Action { OpenChat, OpenComposer }

  /** Accessible and visible label of the capsule. */
  const val LABEL = "Taku"
  const val HINT = "Tap to chat, double tap to type, hold to talk"
  const val DESCRIPTION = "Taku. $HINT"

  private val threadId = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$")

  /**
   * A finished tap sequence on the entry. [onCapsule]: the first tap landed on the capsule, which
   * never waits for a second tap.
   */
  fun forTap(onCapsule: Boolean, secondTap: Boolean): Action =
    if (secondTap && !onCapsule) Action.OpenComposer else Action.OpenChat

  /** Whether a lifted first tap must wait for the double-tap window before it acts. */
  fun waitsForSecondTap(onCapsule: Boolean): Boolean = !onCapsule

  /**
   * The `threadId` extra for the chat activity, from the gateway's `readMainThread`. Only a real
   * thread ID is passed; with none (TAKU has no thread yet, or the read failed) the chat resolves
   * its Single Chat startup itself, so the entry never fails because of a missing record.
   */
  fun threadExtra(mainThread: String?): String? = mainThread?.trim()?.takeIf { threadId.matches(it) }
}
