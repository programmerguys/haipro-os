// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import org.json.JSONObject

/**
 * Fusion FM-1: what one task's notification says ([FusionTaskNotices]), with no Android in it, so the wording,
 * the lock-screen title and "running is ongoing, never promoted" are tested on the JVM (test-fusion-tasks-host.sh).
 */
internal object FusionTaskNoticesText {
    /** What one task's notification says; pure, so it is tested without Android. */
    data class Notice(val title: String, val text: String, val publicTitle: String, val ongoing: Boolean, val view: Boolean, val cancel: Boolean)

    /** The words, from `fusion_notch_strings.xml`. */
    data class Words(val running: String, val needs: String, val done: String, val failed: String, val view: String)

    /** [state] is TaskDetails.notificationState (`{state, prompt, message}`); null for a state this does not know. */
    @JvmStatic
    fun notice(state: JSONObject, words: Words): Notice? {
        val task = firstLine(state.optString("prompt")).ifEmpty { "Taku" }.let { cut(it, 80) }
        val (label, ongoing) = when (state.optString("state")) {
            "queued", "running" -> words.running to true
            "needs_user" -> words.needs to false
            "completed", "done" -> words.done to false
            "failed" -> words.failed to false
            "cancelled" -> return Notice("", "", "", ongoing = false, view = false, cancel = true)
            else -> return null
        }
        val title = "$label · $task"
        // The title already names the task: the text is only what it adds (the result, the question), never the
        // task again. Running, or ended with nothing to say: no text (and no BigText) at all.
        val text = if (ongoing) "" else cut(state.optString("message").trim(), 400).takeUnless { it == task }.orEmpty()
        return Notice(title, text, label, ongoing, view = state.optString("state") == "needs_user", cancel = false)
    }

    private fun firstLine(text: String): String = text.trim().lineSequence().firstOrNull()?.trim().orEmpty()

    private fun cut(text: String, max: Int): String {
        val count = text.codePointCount(0, text.length)
        return if (count <= max) text else text.substring(0, text.offsetByCodePoints(0, max)) + "…"
    }
}
