package org.agentos.agent.bridge

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Taku, the standalone Agent: the conversation Activity (`org.agentos.agent.MainActivity`, the Expo router app with
 * AgentChatScreen) as Home's one global way to the Agent. There is no -1 page any more; everything that used to page
 * there opens this instead:
 *
 * - the AI entry at the bottom of Home (taku-home: a tap, or a short swipe up from the arc; double tap still types and
 *   a hold still talks through Home's own composer, AssistantSession),
 * - the Taku icon on the desktop (taku-home LauncherPresentation.ownListed) and Live Lab's "打开 Taku Agent",
 * - a live desktop's `liveKit.openAgent()` (`TakuHomeBridge.openAgent`, taku-home LiveHomeBridgeModule), so a
 *   full-screen desktop that hid the entry (`setChromeHidden(true)`) still has a way to Taku,
 * - Fusion's `FusionSeams.HomeRequest.OpenAgent` (taku-home; the fleet widget).
 *
 * It launches exactly as a launcher icon does ([LAUNCH]): MAIN + LAUNCHER on its own task with
 * RESET_TASK_IF_NEEDED, so a running conversation comes back to the front as it was left (thread, scroll, draft)
 * instead of a fresh copy; Home and Back return to the desktop and keep that task alive. The power / side key and
 * the system assistant are unchanged (taku-home SystemAssistantSession, HomeActivity.requestAssistant); the island
 * and notifications keep opening a specific thread (AssistantSession.openConversation). It lives here, in the bridge
 * module, so Home and Live Lab share one launch.
 */
object StandaloneAgent {
  /** The conversation Activity; it lives in Home's own package. */
  const val ACTIVITY = "org.agentos.agent.MainActivity"
  /** `source` extra, for logs and the conversation's own analytics only; nothing routes on it. */
  const val EXTRA_SOURCE = "org.agentos.agent.extra.AGENT_SOURCE"

  const val SOURCE_ENTRY = "home-entry"
  const val SOURCE_LIVE_DESKTOP = "live-desktop"
  const val SOURCE_FUSION = "fusion"
  const val SOURCE_LIVE_LAB = "live-lab"

  /** What [intent] sets, as plain values so a JVM test can pin it without Android. */
  data class Launch(val action: String, val category: String, val className: String, val flags: Int)

  val LAUNCH = Launch(
    action = Intent.ACTION_MAIN,
    category = Intent.CATEGORY_LAUNCHER,
    className = ACTIVITY,
    // Compile-time constants: inlined, so LAUNCH reads without an Android runtime.
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
  )

  fun intent(packageName: String, source: String): Intent = Intent(LAUNCH.action)
    .addCategory(LAUNCH.category)
    .setClassName(packageName, LAUNCH.className)
    .addFlags(LAUNCH.flags)
    .putExtra(EXTRA_SOURCE, source)

  /** Brings Taku to the front; false when the Activity could not be started (never throws). */
  fun open(context: Context, source: String): Boolean = try {
    context.startActivity(intent(context.packageName, source))
    true
  } catch (e: RuntimeException) {
    Log.w(TAG, "could not open the standalone Agent from $source", e)
    false
  }

  private const val TAG = "TakuHome"
}
