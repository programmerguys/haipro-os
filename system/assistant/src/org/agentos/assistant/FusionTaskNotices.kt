// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import org.json.JSONObject

/**
 * Fusion seam (FM-0) in [TaskNotificationReceiver]: one notice per task instead of the shared notification 42.
 * Owned by FM-1, which fills it in (quiet channel, one notification per task, no promotion while running). Until
 * then it handles nothing, so every task update takes the receiver's existing path.
 */
internal object FusionTaskNotices {
    /** True when the Fusion notice took this update; the receiver then posts nothing of its own. */
    @JvmStatic
    fun handle(context: Context, taskId: String, state: JSONObject): Boolean = false
}
