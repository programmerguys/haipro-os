package org.agentos.agent.live.recording

import java.nio.ByteBuffer

internal enum class Track { PICTURE, SOUND }

/** The file format. [F] describes a track. */
internal interface Container<F> {
    fun add(format: F): Int

    fun start()

    fun write(
        track: Int,
        data: ByteBuffer,
        size: Int,
        micros: Long,
        key: Boolean,
    )

    /** The last picture stays until [micros]. */
    fun end(
        track: Int,
        micros: Long,
    )

    /** Completes the file. Without this nothing can play it. */
    fun stop()

    fun release()
}

/**
 * Puts picture and sound into one file. The format wants to know both before the first sample, and time that only moves
 * forward, while the encoders begin whenever they are ready. One thread.
 */
internal class Mp4Writer<F>(
    private val container: Container<F>,
) {
    private class Sample(
        val track: Track,
        val data: ByteBuffer,
        val micros: Long,
        val key: Boolean,
    )

    private val missing = Track.entries.toMutableSet()
    private val formats = mutableMapOf<Track, F>()
    private val numbers = mutableMapOf<Track, Int>()
    private val last = mutableMapOf<Track, Long>()
    private val waiting = ArrayDeque<Sample>()
    private var started = false

    /** What the file has grown to. */
    var bytes = 0L
        private set

    /** There is something to see. */
    val playable get() = Track.PICTURE in last

    fun format(
        track: Track,
        format: F,
    ) {
        check(!started) { "$track came too late" }
        formats[track] = format
        missing -= track
        startIfComplete()
    }

    /** Its encoder does not work. The rest is still worth having. */
    fun without(track: Track) {
        if (started) return
        missing -= track
        waiting.removeAll { it.track == track }
        startIfComplete()
    }

    private fun startIfComplete() {
        if (missing.isNotEmpty() || formats.isEmpty()) return
        for (track in Track.entries) formats[track]?.let { numbers[track] = container.add(it) }
        container.start()
        started = true
        while (waiting.isNotEmpty()) waiting.removeFirst().let { write(it.track, it.data, it.micros, it.key) }
    }

    /** [data] is only used during the call. */
    fun sample(
        track: Track,
        data: ByteBuffer,
        micros: Long,
        key: Boolean,
    ) {
        if (started) return write(track, data, micros, key)
        val copy = ByteBuffer.allocateDirect(data.remaining()).put(data)
        copy.flip()
        waiting += Sample(track, copy, micros, key)
    }

    private fun write(
        track: Track,
        data: ByteBuffer,
        micros: Long,
        key: Boolean,
    ) {
        val number = numbers[track] ?: return
        val before = last[track]
        // Nothing can be shown before the first complete picture.
        if (before == null && track == Track.PICTURE && !key) return
        val at = maxOf(micros, if (before == null) 0 else before + 1)
        val size = data.remaining()
        container.write(number, data, size, at, key)
        last[track] = at
        bytes += size
    }

    /** True when there is a file that plays. The picture stays until [micros]. */
    fun close(micros: Long): Boolean =
        try {
            if (started && playable) {
                container.end(numbers.getValue(Track.PICTURE), maxOf(micros, last.getValue(Track.PICTURE) + 1))
                container.stop()
                true
            } else {
                false
            }
        } finally {
            container.release()
        }
}
