package org.agentos.assistant

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import org.json.JSONException
import org.json.JSONObject

internal object TaskDetails {
    private val taskIdPattern = Regex("[0-9]{1,20}")
    private const val maxRecordBytes = 256 * 1024
    private val sharedTasks = File("/data/local/agentos/runtime/tasks")

    @JvmStatic
    fun validTaskId(value: String?): Boolean = value != null && taskIdPattern.matches(value)

    @JvmStatic
    fun notificationThread(filesDir: File, taskId: String): String? = try {
        val directory = taskDirectory(filesDir, taskId)
        val request = readRecord(File(directory, "request.json"), taskId)
        readState(directory, taskId)
        val conversation = request.opt("conversationId") as? String
        conversation?.takeIf(AgentGatewayProtocol::isUuid)
    } catch (_: IOException) {
        // The detail page resolves the original task ID and displays the failure.
        null
    }

    @JvmStatic
    @Throws(IOException::class)
    fun notificationState(filesDir: File, taskId: String): JSONObject =
        readState(taskDirectory(filesDir, taskId), taskId)

    @JvmStatic
    @Throws(IOException::class)
    fun read(filesDir: File, taskId: String): JSONObject {
        val directory = taskDirectory(filesDir, taskId)
        val request = readRecord(File(directory, "request.json"), taskId)
        val state = readState(directory, taskId)
        return JSONObject().put("taskId", taskId)
            .put("state", state.optString("state"))
            .put("prompt", request.optString("displayPrompt", state.optString("prompt")))
            .put("message", state.optString("message"))
            .also { detail -> LiveAgyContext.receipt(request)?.let { detail.put(LiveAgyContext.RECEIPT, it) } }
    }

    private fun taskDirectory(filesDir: File, taskId: String): File {
        if (!validTaskId(taskId)) throw IOException("INVALID_TASK_ID")
        val local = File(filesDir, "runtime/tasks/$taskId")
        return if (local.isDirectory) local else File(sharedTasks, taskId).takeIf { it.isDirectory } ?: local
    }

    private fun readState(directory: File, taskId: String): JSONObject {
        val state = readRecord(File(directory, "state.json"), taskId)
        if ((state.opt("state") as? String).isNullOrBlank()) throw IOException("TASK_UNAVAILABLE")
        if (state.has("prompt")) state.put("prompt", LegacyMenuFrame.userText(state.optString("prompt")))
        return state
    }

    private fun readRecord(path: File, taskId: String): JSONObject = try {
        val bytes = Files.newInputStream(path.toPath()).use { it.readNBytes(maxRecordBytes + 1) }
        if (bytes.size > maxRecordBytes) throw IOException("TASK_UNAVAILABLE")
        val value = JSONObject(bytes.toString(Charsets.UTF_8))
        if (value.opt("id") != taskId) throw IOException("TASK_UNAVAILABLE")
        value
    } catch (_: NoSuchFileException) {
        throw IOException("TASK_NOT_FOUND")
    } catch (_: IOException) {
        throw IOException("TASK_UNAVAILABLE")
    } catch (_: JSONException) {
        throw IOException("TASK_UNAVAILABLE")
    }
}
