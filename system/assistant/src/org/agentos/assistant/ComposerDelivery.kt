package org.agentos.assistant

import android.content.Context
import java.io.File
import java.io.IOException
import org.agentos.lab.ComposerInput
import org.json.JSONObject

internal object ComposerDelivery {
    /** Longest a submit waits for its invocation's capture handoff (AssistantInvocationCapture.awaitReceived). */
    const val CAPTURE_HANDOFF_WAIT_MS = 1_500L

    @JvmStatic
    fun createThread(): JSONObject = TaskRequests.control("thread/start", JSONObject())

    @JvmStatic
    fun move(context: Context, input: JSONObject): JSONObject {
        val target = input.getString("targetThreadId")
        val loaded = TaskRequests.control("thread/read", JSONObject().put("threadId", target))
        if (loaded.optBoolean("threadUnavailable") || !loaded.optBoolean("loaded") || target != loaded.optString("threadId"))
            throw IOException("THREAD_UNAVAILABLE")
        val native = NativeClient.state(target)
        if (!native.optBoolean("ready")) throw IOException("THREAD_UNAVAILABLE")
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        if (!loaded.optBoolean("freshEmpty") || native.optString("activeTurnId").isNotEmpty() || !prefs.getString("task-$target", "").isNullOrEmpty())
            throw IOException("DRAFT_TARGET_OCCUPIED")
        return ComposerState.move(prefs, input.getString("revision"), target)
    }

    @JvmStatic
    fun restoreTask(context: Context, input: JSONObject): JSONObject {
        val thread = input.getString("threadId")
        val directory = File(TaskRuntime.TASKS, input.getString("taskId"))
        val request = try { SourceAdapters.readObject(File(directory, "request.json")) }
            catch (_: Exception) { throw IOException("TASK_FAILURE_CHANGED") }
        if (request.optString("conversationId") != thread || thread.isEmpty()) throw IOException("TASK_FAILURE_CHANGED")
        if (request.has("diningRideKey")) throw IOException("WORKFLOW_MANAGED_TASK")
        val state = try { SourceAdapters.readObject(File(directory, "state.json")) }
            catch (_: Exception) { throw IOException("TASK_FAILURE_CHANGED") }
        val status = state.optString("state")
        if (status != "failed" && status != "needs_user") throw IOException("TASK_FAILURE_CHANGED")
        val draftThread = if (input.optBoolean("afresh")) "" else thread
        return ComposerState.restoreTask(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE), draftThread, input.getString("expectedRevision"), request)
    }

    /**
     * Adds a plugin to the draft after God Mode, the Plugin Market's own source, confirms it is
     * installed and enabled. `show` reads the same records `list` does, with their registered tools.
     */
    @JvmStatic
    fun addPlugin(context: Context, input: JSONObject): JSONObject {
        val id = input.getString("pluginId")
        val record = PluginManagerBridge.execute(JSONObject().put("operation", "show").put("argument", id))
        return ComposerState.addPlugin(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE),
            input.getString("threadId"), input.getString("expectedRevision"), ComposerPlugins.resolve(record, id))
    }

    @JvmStatic
    fun setQuote(context: Context, input: JSONObject): JSONObject =
        ComposerState.setQuote(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE),
            input.getString("threadId"), input.getString("expectedRevision"), ComposerQuote.resolve(input.opt("quote")))

    @JvmStatic
    fun call(context: Context, method: String, input: JSONObject): JSONObject {
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        val runtime = MatterRuntime.get(context)
        val id = input.getString("requestId")
        val thread = input.getString("threadId")
        if (method == AgentGatewayProtocol.COMPOSER_SUBMIT) {
            val existing = ComposerState.submission(prefs, id)
            val pollSendIntent = input.optString("pollSendIntentId")
            if (existing == null && pollSendIntent.isNotEmpty()) DiningPollSend.checkSubmission(context, pollSendIntent, thread)
            val invocationId = input.optString("invocationId").ifEmpty { null }
            // A message sent while its invocation's capture is still being handed over (a quick side-key release)
            // waits briefly for it instead of forfeiting the screenshot; outside every composer lock.
            if (existing == null && pollSendIntent.isEmpty() && invocationId != null)
                AssistantInvocationCapture.awaitReceived(invocationId, CAPTURE_HANDOFF_WAIT_MS)
            val reserve = { options: ComposerOptions.SubmissionOptions? ->
                ComposerState.reserveSubmission(prefs, input) { target, output ->
                    checkNotNull(options).apply(prefs, target, output)
                    if (pollSendIntent.isEmpty()) {
                        AssistantInvocationCapture.reserve(context, id, output, invocationId,
                            input.optBoolean("includeInvocationScreenshot", true))
                    }
                }
            }
            val (request, created) = try {
                // A replay needs no options; a new request is reserved with options prepared
                // again if the model connection changes meanwhile (apply runs before any effect).
                if (existing != null) reserve(null) else ComposerOptions.withSubmission(context, reserve)
            } catch (failure: Exception) {
                synchronized(ComposerPreferences::class.java) {
                    if (ComposerState.submission(prefs, id) == null) AssistantInvocationCapture.discard(context, id)
                }
                throw failure
            }
            if (!created) return runtime.panels.composerReceipt(request)
            val services = runtime.services
            val receipt = when (request.getString("action")) {
                "continue" -> runtime.panels.continueComposer(request)
                "steer" -> steer(context, services, request)
                else -> services.submit(request)
            }
            finish(context, prefs, request, receipt)
            return receipt
        }
        val request = ComposerState.submission(prefs, id)
        if (request == null) {
            if (method == AgentGatewayProtocol.COMPOSER_RECEIPT && input.has("action")) return runtime.panels.composerReceipt(input)
            if (method == AgentGatewayProtocol.COMPOSER_RECEIPT) return JSONObject().put("threadId", thread).put("requestId", id).put("state", "missing")
            throw IOException("REQUEST_UNAVAILABLE")
        }
        if (request.getString("threadId") != thread) throw IOException("REQUEST_ID_REUSED")
        val receipt = runtime.panels.composerReceipt(request)
        if (method == AgentGatewayProtocol.COMPOSER_SETTLE) finish(context, prefs, request, receipt)
        if (method == AgentGatewayProtocol.COMPOSER_RELEASE) {
            if (receipt.optString("state") in setOf("queued", "accepted", "notSent")) finish(context, prefs, request, receipt)
            else ComposerState.releaseSubmission(prefs, thread, id)
            return ComposerState.read(prefs, thread)
        }
        return receipt
    }

    private fun finish(context: Context, prefs: android.content.SharedPreferences, request: JSONObject, receipt: JSONObject) {
        val state = receipt.optString("state")
        if (state == "queued" || state == "accepted") ComposerState.finishSubmission(prefs, request, true)
        else if (state == "notSent") ComposerState.finishSubmission(prefs, request, false)
        AssistantInvocationCapture.settle(context, request, receipt)
        try { ComposerAttachments.sweep(context) } catch (_: Exception) { }
    }

    private fun steer(context: Context, services: PanelNativeServices, request: JSONObject): JSONObject {
        val thread = request.getString("threadId")
        val turn = request.getString("expectedTurnId")
        val text = request.getString("text")
        fun turnParams(): JSONObject {
            val options = request.getJSONObject("options")
            val input = ComposerInput.text(text)
            ComposerInput.appendQuote(input, options.optJSONObject("quote"))
            ComposerInput.appendPlugins(input, options.optJSONArray("plugins"))
            val attachmentsRoot = if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir
            return ComposerInput.turnParams(attachmentsRoot, thread, text, input, options.getJSONArray("attachments"))
                .put("expectedTurnId", turn)
        }
        lateinit var params: JSONObject
        return services.submissions.steer(request.getString("requestId"), thread, turn, text, {
            val state = NativeClient.state(thread)
            // agy and the T3 Engine take no input into a running turn: nothing is sent, the message is
            // queued as the conversation's next turn by the fallback below (quick, never "busy").
            if (turn != state.optString("activeTurnId") || PanelNativeServices.queuesFollowUps(state)) throw IOException("TURN_CHANGED")
            params = turnParams()
            services.appendScreenshot(request, params.getJSONArray("input"))
        }, {
            NativeClient.rpcSync("turn/steer", params)
        }, object : AgentGatewaySubmissions.Fallback {
            override fun check() {
                turnParams()
                services.checkScreenshot(request)
                services.checkFollowUp(thread)
            }
            override fun publish(before: TaskRequests.BeforePublish): String = services.publish(request, before)
            override fun published(taskId: String): Boolean = taskId.matches(Regex("[0-9]{1,20}")) && File(File(TaskRuntime.TASKS, taskId), "ready").isFile
        })
    }
}
