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
    @JvmOverloads
    fun call(context: Context, method: String, input: JSONObject, ownerSubmission: Boolean = false): JSONObject {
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
            var ownerText = false
            var authorGrant: LocalAuthorOrigin.Grant? = null
            val reserve = { options: ComposerOptions.SubmissionOptions? ->
                ComposerState.reserveSubmission(prefs, input) { target, output ->
                    checkNotNull(options).apply(prefs, target, output)
                    // Capture under the same composer monitor as the full permission snapshot.
                    // A permission change between reservation and publication invalidates this grant.
                    ownerText = ownerSubmission && input.optString("action") == "sendMessage" &&
                        invocationId == null && pollSendIntent.isEmpty() && output.opt("permissionMode") == "full" &&
                        !output.optBoolean("includeScreenshot") && output.getJSONArray("attachments").length() == 0 &&
                        (input.optJSONArray("pluginIds")?.length() ?: 0) == 0 && input.optString("quoteId").isEmpty()
                    if (ownerText) authorGrant = LocalAuthorOrigin.capture(target)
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
                // Only a fresh, direct owner submission can reach the optional local author.
                // The transport supplies this bit after checking Binder identity, never the client.
                // A reservation replay above cannot promote a previously untrusted request.
                else -> services.submit(request, ownerText, authorGrant)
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

    /**
     * The user's message while a turn runs: live steer, by what the conversation's runtime really supports.
     *
     * - Codex: native `turn/steer` into the running turn (`steerMode: "live"`).
     * - agy (`state.steer == "boundary"`): ACP has no mid-turn input, so the message is published as a durable
     *   continuation task (`steerOf` = the running turn) and the turn is asked to yield at its next safe tool
     *   boundary (`turn/yield`): no write is ever cut, and the continuation runs at once in the same session
     *   (`steerMode: "boundary"`).
     * - T3 Engine (`state.steer == "queue"`): no boundary is observable, so nothing is stopped; the message runs
     *   after the turn and says so (`steerMode: "queued"`, `steerFallbackReason`).
     * - The turn already ended (or Codex says it did, `SteerNotSubmitted`): a normal new turn
     *   (`steerMode: "newTurn"`). Either way exactly one effect happens per `requestId` (the receipt fence).
     */
    private fun steer(context: Context, services: PanelNativeServices, request: JSONObject): JSONObject {
        val thread = request.getString("threadId")
        val turn = request.getString("expectedTurnId")
        val text = request.getString("text")
        val requestId = request.getString("requestId")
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
        // What the preflight saw: how this message can reach the turn it was written for.
        var route = SteerRoute.TURN_ENDED
        val receipt = services.submissions.steer(requestId, thread, turn, text, {
            route = SteerRoute.of(NativeClient.state(thread), turn)
            // Anything but a native steer is published as the conversation's next task by the fallback below.
            if (route != SteerRoute.NATIVE) throw IOException("TURN_CHANGED")
            params = turnParams()
            services.appendScreenshot(request, params.getJSONArray("input"))
        }, {
            NativeClient.rpcSync("turn/steer", params).put("steerMode", "live")
        }, object : AgentGatewaySubmissions.Fallback {
            override fun check() {
                turnParams()
                services.checkScreenshot(request)
                services.checkFollowUp(thread)
            }
            override fun publish(before: TaskRequests.BeforePublish): String =
                services.publish(if (route == SteerRoute.BOUNDARY) continuation(request, turn) else request, before)
            override fun published(taskId: String): Boolean = taskId.matches(Regex("[0-9]{1,20}")) && File(File(TaskRuntime.TASKS, taskId), "ready").isFile
        })
        if (receipt.optBoolean("replayed") || receipt.optString("state") != "accepted") return receipt
        val result = receipt.optJSONObject("result") ?: return receipt
        if (!result.optBoolean("queuedAfterTurn") || result.has("steerMode")) return receipt
        val mode = when (route) {
            SteerRoute.BOUNDARY -> try {
                // The continuation is durable now; only then may the running turn be asked to make room for it.
                val yielded = NativeClient.rpcSync("turn/yield", JSONObject().put("threadId", thread)
                    .put("expectedTurnId", turn).put("taskId", receipt.getString("taskId")))
                JSONObject().put("steerMode", "boundary").put("waitingFor", yielded.optJSONArray("waitingFor") ?: org.json.JSONArray())
            } catch (refused: Exception) {
                val why = refused.message ?: ""
                when {
                    why.contains("TURN_CHANGED") -> SteerRoute.mode("newTurn", "TURN_ENDED")
                    why.contains("STEER_BEHIND_QUEUE") -> SteerRoute.mode("queued", "BEHIND_QUEUED_TASK")
                    else -> SteerRoute.mode("queued", "YIELD_UNAVAILABLE")
                }
            }
            SteerRoute.QUEUE -> SteerRoute.mode("queued", "RUNTIME_NO_MIDTURN_INPUT")
            SteerRoute.OTHER_TURN -> SteerRoute.mode("queued", "TURN_CHANGED")
            SteerRoute.NATIVE, SteerRoute.TURN_ENDED -> SteerRoute.mode("newTurn", "TURN_ENDED")
        }
        // Saved with the receipt, so a replay (and the app after a restart) reads the same mode.
        try { services.submissions.annotateSteer(requestId, thread, mode) } catch (_: Exception) { }
        for (key in mode.keys()) result.put(key, mode.get(key))
        return receipt
    }

    /** [request] published as the durable continuation of [turn] (the broker folds and yields only for these). */
    private fun continuation(request: JSONObject, turn: String): JSONObject {
        val copy = JSONObject(request.toString())
        copy.getJSONObject("options").put("steerOf", turn)
        return copy
    }
}

/** How a steer can reach the turn it targets, from the broker's `state` for that conversation. */
internal enum class SteerRoute {
    NATIVE, BOUNDARY, QUEUE, OTHER_TURN, TURN_ENDED;

    companion object {
        @JvmStatic
        fun of(state: JSONObject, turn: String): SteerRoute {
            val active = state.optString("activeTurnId")
            return when {
                active.isEmpty() -> TURN_ENDED
                active != turn -> OTHER_TURN
                !PanelNativeServices.queuesFollowUps(state) -> NATIVE
                state.optString("steer") == "boundary" -> BOUNDARY
                else -> QUEUE
            }
        }

        @JvmStatic
        fun mode(mode: String, reason: String): JSONObject = JSONObject().put("steerMode", mode).put("steerFallbackReason", reason)
    }
}
