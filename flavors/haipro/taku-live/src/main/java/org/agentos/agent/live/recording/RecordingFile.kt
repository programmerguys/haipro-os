package org.agentos.agent.live.recording

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

sealed interface RecordingState {
    data object Off : RecordingState

    /** [since]: wall clock. */
    data class Running(
        val since: Long,
    ) : RecordingState

    data object Saving : RecordingState

    /** [path] below the phone's shared storage. [cut]: why it ended before the session, if it did. */
    data class Saved(
        val path: String,
        val cut: String? = null,
    ) : RecordingState

    data class Failed(
        val reason: String,
    ) : RecordingState
}

/** A place for one file that nobody sees until it is complete. */
internal interface RecordingEntry {
    val path: String

    fun publish()

    fun discard()
}

/**
 * The way of one recording from the first picture to the gallery. Whatever goes wrong, it ends exactly once, and either
 * with a file that plays or with none.
 */
internal class RecordingFile(
    private val onState: (RecordingState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var entry: RecordingEntry? = null

    var state: RecordingState = RecordingState.Off
        private set(value) {
            field = value
            onState(value)
        }

    private val ended get() = state is RecordingState.Saved || state is RecordingState.Failed

    fun created(entry: RecordingEntry) {
        check(state == RecordingState.Off && this.entry == null)
        this.entry = entry
    }

    fun running() {
        check(state == RecordingState.Off && entry != null)
        state = RecordingState.Running(now())
    }

    /** The picture has stopped, the file is being completed. */
    fun saving() {
        if (state is RecordingState.Running) state = RecordingState.Saving
    }

    /** [playable]: the file was completed. [problem]: why it ended early, if it did. */
    fun ended(
        playable: Boolean,
        problem: String? = null,
    ) {
        if (ended) return
        val file = entry
        state =
            when {
                file == null -> RecordingState.Failed(problem ?: NOTHING)
                !playable -> {
                    runCatching(file::discard)
                    RecordingState.Failed(problem ?: NOTHING)
                }
                else ->
                    try {
                        file.publish()
                        RecordingState.Saved(file.path, problem)
                    } catch (_: Exception) {
                        runCatching(file::discard)
                        RecordingState.Failed("无法保存到相册")
                    }
            }
    }

    /** Nobody wants it: the session never began. */
    fun dropped() {
        if (ended) return
        runCatching { entry?.discard() }
        state = RecordingState.Off
    }

    companion object {
        const val NOTHING = "会话太短，没有录到画面"
        const val DIRECTORY = "Movies/TakuLive"

        fun name(at: LocalDateTime) = "taku_live_${at.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))}.mp4"
    }
}

/** An entry of the phone's media library. It needs no storage permission, and is in the gallery as soon as it is published. */
@RequiresApi(30)
internal class GalleryEntry private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    val file: ParcelFileDescriptor,
    override val path: String,
) : RecordingEntry {
    override fun publish() {
        file.close()
        check(resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) == 1)
    }

    override fun discard() {
        runCatching(file::close)
        resolver.delete(uri, null, null)
    }

    companion object {
        fun create(
            context: Context,
            name: String,
        ): GalleryEntry {
            val resolver = context.contentResolver
            val values =
                ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, RecordingFile.DIRECTORY)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: throw IOException("no entry")
            return try {
                GalleryEntry(resolver, uri, checkNotNull(resolver.openFileDescriptor(uri, "rw")), "${RecordingFile.DIRECTORY}/$name")
            } catch (unusable: Exception) {
                resolver.delete(uri, null, null)
                throw unusable
            }
        }

        /** What a killed process left behind. Nothing can play it, and nobody sees it. */
        fun removeUnfinished(context: Context) {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val unfinished =
                Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Video.Media.OWNER_PACKAGE_NAME}=? AND ${MediaStore.Video.Media.RELATIVE_PATH}=?")
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(context.packageName, "${RecordingFile.DIRECTORY}/"))
                }
            context.contentResolver.query(collection, arrayOf(MediaStore.Video.Media._ID), unfinished, null)?.use {
                while (it.moveToNext()) context.contentResolver.delete(ContentUris.withAppendedId(collection, it.getLong(0)), null, null)
            }
        }

        fun freeBytes(): Long = Environment.getExternalStorageDirectory().usableSpace
    }
}
