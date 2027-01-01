package org.agentos.agent.live.skydive

/**
 * Listens and recognises on the phone itself, for a model that only reads. The phone cannot do this and speak at the same
 * time: both need the Audio Engine, which serves one at a time, and it would hear its own voice.
 */
internal interface Ears {
    /** Called on the main thread. */
    interface Listener {
        /** The first words of a request. */
        fun started()

        /** The whole of it. The last word was [silentFor] ago. */
        fun said(
            text: String,
            silentFor: Long,
        )

        /** What began is not going to be a request. */
        fun dropped()

        /** The phone cannot listen, or can again. */
        fun failed(broken: Boolean)

        /** From 0 to 1, about ten times a second. */
        fun level(loudness: Float)
    }

    /** Main thread. */
    fun listen(enabled: Boolean)

    /** The phone is about to speak. Returns once the Engine is free for that. Afterwards this listens again by itself. */
    suspend fun rest()

    fun close()
}
