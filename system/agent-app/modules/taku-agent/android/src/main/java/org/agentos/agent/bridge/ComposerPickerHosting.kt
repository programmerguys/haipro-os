package org.agentos.agent.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * Pure decisions of the composer picker's two hosts, kept free of Android so unit tests pin them.
 *
 * - [Host.CONVERSATION]: the conversation Activity is resumed in front, so the picker opens over it
 *   (the original path, results parked in its registry across recreation).
 * - [Host.TRAMPOLINE]: anything else (a chat drawn outside the conversation Activity: Taku Home's -1 page was
 *   the original one and is gone, so today only an Activity that is not resumed). The picker opens over whatever
 *   is in front through [ComposerPickerHostActivity], a transparent Activity in a task of its own. The
 *   conversation Activity is never used here: launching from it while it is stopped behind Home (it
 *   may still be ReactHost's current Activity) would bring its whole task to the front over Home.
 */
internal object ComposerPickerRules {
  enum class Host { CONVERSATION, TRAMPOLINE }

  /** [conversationResumed]: the conversation Activity exists, is ReactHost's current one and is RESUMED. */
  fun host(conversationResumed: Boolean): Host = if (conversationResumed) Host.CONVERSATION else Host.TRAMPOLINE

  /** What a newly created trampoline does with the request it finds. */
  enum class Arrival {
    /** First creation: ask for the camera if needed, then open the picker. */
    START,
    /** Recreated while the camera permission dialog was up: wait for its parked result. */
    AWAIT_PERMISSION,
    /** Recreated while the picker was up: wait for its parked result. */
    AWAIT_RESULT,
    /** Nothing it can serve (picker closed, request finished or timed out, a fresh process): finish. */
    FINISH,
  }

  fun arrival(closed: Boolean, hostedPending: Boolean, transferring: Boolean, asking: Boolean, launched: Boolean): Arrival = when {
    closed || !hostedPending || transferring -> Arrival.FINISH
    launched -> Arrival.AWAIT_RESULT
    asking -> Arrival.AWAIT_PERMISSION
    else -> Arrival.START
  }

  /** What the trampoline going away means for its request. */
  enum class Departure {
    /** Back, a swipe away, or finished by the system with no result: the pick resolves as cancelled. */
    CANCEL,
    /** A configuration change: the system recreates it and it collects the parked result. */
    AWAIT_RECREATION,
    /** The selection is already being attached, or the Activity serves no request: nothing to do. */
    NONE,
  }

  fun departure(ownsRequest: Boolean, finishing: Boolean, transferring: Boolean): Departure = when {
    !ownsRequest || transferring -> Departure.NONE
    finishing -> Departure.CANCEL
    else -> Departure.AWAIT_RECREATION
  }

  /**
   * How long a started trampoline may take to arrive. Android may drop a start without telling the
   * caller (a background-launch block); the pick must then fail instead of holding PICKER_BUSY forever.
   */
  const val ARRIVAL_TIMEOUT_MS = 5_000L

  /**
   * Flags for starting the trampoline from the application context. NEW_TASK is required off an
   * Activity and, with the manifest's empty taskAffinity, puts it in a task of its own rather than
   * the app's (the conversation Activity's) task. Nothing here may reorder, clear or reuse another
   * task: no CLEAR_TOP, REORDER_TO_FRONT, CLEAR_TASK, SINGLE_TOP or MULTIPLE_TASK.
   */
  const val START_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
}

/** The trampoline's link to the one live [ComposerPicker] (one per TakuAgentModule instance). */
internal object ComposerPickerHosting {
  @Volatile private var picker: ComposerPicker? = null

  fun bind(owner: ComposerPicker) { picker = owner }
  fun unbind(owner: ComposerPicker) { if (picker === owner) picker = null }

  fun start(context: Context) {
    context.startActivity(Intent(context, ComposerPickerHostActivity::class.java).addFlags(ComposerPickerRules.START_FLAGS))
  }

  /** False when no request wants this trampoline; it then finishes at once. */
  fun arrived(host: ComponentActivity): Boolean = picker?.onHostArrived(host) ?: false

  fun departed(host: Activity) { picker?.onHostDeparted(host) }
}

/**
 * Transparent, task-less stand-in for the conversation Activity while a composer picker opens without it in
 * front: it owns the activity-result registry the system picker, camera and camera permission answer to, then
 * finishes, and its task goes with it, leaving whatever was in front exactly where it was.
 *
 * Manifest contract (pinned by ComposerPickerManifestTest): not exported, excluded from and removed
 * from recents, an empty taskAffinity so it never joins the conversation Activity's task, a
 * translucent theme, and never noHistory (it must survive in the back stack to receive the result).
 */
class ComposerPickerHostActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (!ComposerPickerHosting.arrived(this)) finish()
  }

  override fun onDestroy() {
    ComposerPickerHosting.departed(this)
    super.onDestroy()
  }
}
