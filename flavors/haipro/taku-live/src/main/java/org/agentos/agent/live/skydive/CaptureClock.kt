package org.agentos.agent.live.skydive

/**
 * Turns the time that the service gives for a picture into the phone's own.
 *
 * The service has that time from WebRTC, which looks at the phone's clock once in the life of the process and counts on
 * from there with a timer that stands still while the phone sleeps. After a night, or an hour in a pocket, it is that much
 * behind, and every picture seemed too old to act on until the process was restarted. A clock that the network sets right
 * moves them apart as well.
 */
internal class CaptureClock(
    private val wall: () -> Long = System::currentTimeMillis,
    private val awake: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var apart: Long? = null

    /** WebRTC looks at the clock now, unless it already has. */
    @Synchronized
    fun connecting() {
        if (apart == null) apart = wall() - awake()
    }

    /** How far WebRTC's clock is behind the phone's. Negative once the phone's was set back. */
    @Synchronized
    fun behind(): Long = apart?.let { wall() - awake() - it } ?: 0

    /**
     * [captured] by the phone's clock. [first]: when the session sent its first picture. The model cannot have seen an
     * earlier one, nor one from the future, so a time that cannot be right is replaced by a likely one: what happened on
     * the screen since is checked anyway, see [org.agentos.agent.live.control.FrameFence].
     */
    fun phoneTime(
        captured: Long,
        first: Long,
    ): Long {
        val now = wall()
        val possible = first - SLACK_MS..now + SLACK_MS
        return listOf(captured + behind(), captured).firstOrNull { it in possible } ?: (now - USUAL_MS)
    }

    companion object {
        const val SLACK_MS = 1_000L

        /** From the picture to the command that it led to, on a good connection. */
        const val USUAL_MS = 1_000L

        /** One for the process, like the clock it follows. */
        val shared = CaptureClock()
    }
}
