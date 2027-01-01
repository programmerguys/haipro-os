package org.agentos.agent.live.log

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * One file of JSON lines per session, the newest [keep] of them. Each line reaches the file at once, so a session that dies
 * with the process leaves everything but its last turns. A full disk costs the log, not the session.
 */
class SessionLogFiles(
    private val directory: File,
    private val keep: Int = 30,
    @OptIn(ExperimentalCoroutinesApi::class)
    dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val onProblem: (IOException) -> Unit = {},
) {
    private val writing = CoroutineScope(SupervisorJob() + dispatcher)

    /** [secrets] is read once, away from the caller's thread. */
    fun begin(
        startedAt: ZonedDateTime,
        sessionId: String,
        secrets: () -> Collection<String>,
    ): (JsonObject) -> Unit {
        val file = File(directory, startedAt.format(STAMP) + "-" + sessionId + SUFFIX)
        val known by lazy(LazyThreadSafetyMode.NONE, secrets)
        var broken = false
        writing.launch {
            names().drop(keep - 1).forEach { File(directory, it).delete() }
        }
        return { line ->
            writing.launch {
                if (broken) return@launch
                try {
                    directory.mkdirs()
                    file.appendText(Sensitive.scrub(line, known).toString() + "\n")
                } catch (error: IOException) {
                    broken = true
                    onProblem(error)
                }
            }
        }
    }

    /** The newest first. */
    fun names(): List<String> = directory.list().orEmpty().filter(NAME::matches).sortedDescending()

    /** Null for anything that is not the name of a log. */
    fun file(name: String): File? = File(directory, name).takeIf { NAME.matches(name) && it.isFile }

    companion object {
        const val DIRECTORY = "taku-live-logs"
        private const val SUFFIX = ".jsonl"
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        private val NAME = Regex("\\d{8}-\\d{6}-[A-Za-z0-9-]{1,64}\\.jsonl")
    }
}
