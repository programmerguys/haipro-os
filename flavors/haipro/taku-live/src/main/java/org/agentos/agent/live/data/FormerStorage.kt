package org.agentos.agent.live.data

import android.content.Context
import androidx.core.content.edit

/**
 * Builds before 17 December 2026 kept settings and secrets in other files. Their contents move once,
 * so that an update keeps the sign-in, the API keys and every switch. Delete this when no phone has
 * such a build any more.
 */
internal object FormerStorage {
    const val SETTINGS = "freefall.settings"

    /** Also the name of the Keystore key. */
    const val SECRETS = "freefall.secrets"

    /**
     * [take] stores one entry for good and says whether it did. What it refused is offered again at the next start.
     * Returns true when this call moved the last of them.
     */
    @Synchronized
    fun move(
        context: Context,
        file: String,
        take: (name: String, value: Any) -> Boolean,
    ): Boolean {
        val app = context.applicationContext
        val former = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val entries = former.all.mapNotNull { (name, value) -> value?.let { name to it } }
        if (entries.isEmpty()) return false
        val taken = entries.filter { (name, value) -> take(name, value) }
        if (taken.size == entries.size) return app.deleteSharedPreferences(file)
        former.edit(commit = true) { taken.forEach { (name) -> remove(name) } }
        return false
    }
}
