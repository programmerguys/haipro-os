package org.agentos.agent.live.skydive

import java.nio.ByteBuffer

/**
 * Lets a recording of the session hear what its microphone hears. A second microphone would be silenced by Android, or
 * silence this one.
 */
internal class SoundTap(
    val rate: Int,
) {
    /** What the model may not hear is not recorded either. Any thread. */
    @Volatile var open = false

    /** Called on the recording thread with 16-bit mono at [rate], which is only valid during the call. */
    @Volatile var sink: ((ByteBuffer, Int) -> Unit)? = null

    /** Before [SpeechGate.filter], which silences [pcm] while the phone speaks. */
    fun pass(
        pcm: ByteBuffer,
        bytes: Int,
    ) {
        if (open) sink?.invoke(pcm, bytes)
    }
}
