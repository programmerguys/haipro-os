package org.agentos.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

internal class PanelNativeServices(private val context: Context) {
    companion object {
        /**
         * The broker's state for a conversation whose tasks run one after another on its lane (agy, the T3
         * Engine): such a runtime cannot take input into a running turn, so a steer is published as the
         * conversation's next task. Whether the running turn then yields to it at a safe boundary (agy) or
         * runs to its end first (T3) is `state.steer` ([SteerRoute]).
         */
        @JvmStatic fun queuesFollowUps(state: JSONObject): Boolean = state.optString("followUps") == "queue"
    }

    val submissions = AgentGatewaySubmissions.get(context.filesDir)
    private fun preferences() = context.getSharedPreferences("agent-settings", 0)
    private val installedContractHash: String by lazy {
        context.assets.open("native/reply-contract.json").use { JSONObject(String(it.readBytes(), Charsets.UTF_8)).getString("contractHash") }
    }
    fun contractHash(): String = installedContractHash
    fun reply(input: JSONObject): JSONObject = NativeClient.exchange(input)
    fun threadState(thread: String): String {
        val marker = try { SourceAdapters.readObject(File(TaskRuntime.ROOT, "thread-availability/$thread.json")) } catch (_: Exception) { null }
        val known = if (marker?.optString("schema") == "taku.thread-availability/1" && marker.optString("threadId") == thread) marker.optString("state") else ""
        if (known == "deleted") return "thread-unavailable"
        return try {
            val result = NativeClient.rpcSync("thread/read", JSONObject().put("threadId", thread).put("includeTurns", false))
            if (result.optJSONObject("thread")?.optString("id") == thread) "current" else "thread-unavailable"
        } catch (failure: Exception) {
            val message = failure.message ?: ""
            if (known != "archived" && (message.contains("not found", true) || message.contains("THREAD_NOT_FOUND") || message.contains("deleted", true))) "thread-unavailable" else "offline"
        }
    }
    fun checkSubmit(thread: String) = checkSubmit(thread, false)

    /**
     * A new task for [thread] may be published now. [followUp]: it is the user's next message while a turn
     * runs (a steer the runtime cannot take mid-turn). Where the broker runs the conversation's tasks one
     * after another (agy and the T3 Engine, [queuesFollowUps]) it is published at once and waits its turn
     * there; the user's message is never refused as busy or held until the turn ends.
     */
    fun checkSubmit(thread: String, followUp: Boolean) {
        if (threadState(thread) == "thread-unavailable") throw IOException("SOURCE_THREAD_NOT_FOUND")
        val state = NativeClient.state(thread)
        if (followUp && queuesFollowUps(state)) return
        if (!state.optBoolean("ready") || state.optString("activeTurnId").isNotEmpty()) throw IOException("THREAD_BUSY")
        val priorId = preferences().getString("task-$thread", "")!!
        if (priorId.matches(Regex("[0-9]+"))) {
            val prior = File(TaskRuntime.TASKS, priorId)
            if (File(prior, "ready").isFile && !File(prior, "done").isFile) throw IOException("THREAD_QUEUED")
        }
    }
    /**
     * The checks before a steer's queue-after-turn fallback. A runtime that queues follow-ups answers at
     * once; any other waits (up to ~5 s) for the turn it could not steer to end, as before.
     */
    fun checkFollowUp(thread: String) {
        var attempt = 0
        while (true) {
            try { checkSubmit(thread, true); return } catch (busy: IOException) {
                if (attempt >= 19 || ("THREAD_BUSY" != busy.message && "THREAD_QUEUED" != busy.message)) throw busy
                Thread.sleep(250)
            }
            attempt++
        }
    }
    fun checkScreenshot(input: JSONObject) = AssistantInvocationCapture.check(context, input)
    fun appendScreenshot(input: JSONObject, content: JSONArray) = AssistantInvocationCapture.append(context, input, content)
    fun submit(input: JSONObject): JSONObject {
        // ComposerDelivery already reserved a fresh request. Never wait for the Agent under a submission lock.
        val decision = LiveAgyContext.prepare(context, preferences(), input)
        return submissions.submit(input.getString("requestId"), input.getString("threadId"), input.getString("text"),
            { checkSubmit(input.getString("threadId")); checkScreenshot(input) }, { before -> publish(input, before, decision) })
    }

    fun publish(input: JSONObject, before: TaskRequests.BeforePublish): String = publish(input, before, null)

    private fun publish(input: JSONObject, before: TaskRequests.BeforePublish, decision: LiveAgyContext.Decision?): String {
        val thread = input.getString("threadId")
        val prefs = preferences()
        val options = input.optJSONObject("options")?.let { JSONObject(it.toString()) } ?: JSONObject().also {
            it.put("includeScreenshot", false)
            ComposerOptions.withSubmission(context) { options -> options.apply(prefs, thread, it) }
        }
        if (input.has("options")) options.put("composerRequestId", input.getString("requestId"))
        decision?.apply(prefs, thread, options)
        if (input.optBoolean("requireConfirmation")) options.put("permissionMode", "ask")
        if (input.has("panelUpdate")) options.put("panelUpdate", input.getJSONObject("panelUpdate"))
        if (input.has("panelContext")) options.put("panelContext", input.getString("panelContext"))
        val image = AssistantInvocationCapture.image(context, input)
        try {
            return TaskRequests.submit(input.getString("text"), options.optString("invocationForeground", "Taku Agent"), image, thread, options) { task ->
                before.persist(task)
                if (!prefs.edit().putString("task-$thread", task).commit()) throw IOException("RECEIPT_SAVE_FAILED")
            }
        } finally { image?.recycle() }
    }
    fun notifyDirectory() { context.contentResolver.notifyChange(Uri.parse("content://org.agentos.assistant.open-access/panels"), null) }
    fun notifyMatter(id: String) { context.contentResolver.notifyChange(Uri.parse("content://org.agentos.assistant.open-access/matters").buildUpon().appendPath(id).build(), null) }
    fun open(panel: String) {
        context.startActivity(Intent("org.agentos.agent.action.OPEN_PANEL").setClassName("org.agentos.agent", "org.agentos.agent.home.HomeActivity")
            .putExtra("panelId", panel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }
    fun navigation(): JSONObject {
        val unavailable = JSONObject().put("available", JSONArray()).put("visible", JSONArray()).put("selectedPanelId", JSONObject.NULL)
        return try {
            val answer = context.contentResolver.call(Uri.parse("content://org.agentos.agent.panel-navigation"), "navigation", "{}", null) ?: return unavailable
            val envelope = JSONObject(answer.getString("result", "{}"))
            if (!envelope.optBoolean("ok")) unavailable else envelope.getJSONObject("result").let {
                JSONObject().put("available", JSONArray(it.getJSONArray("available").toString())).put("visible", JSONArray(it.getJSONArray("visible").toString()))
                    .put("selectedPanelId", it.opt("selectedPanelId") ?: JSONObject.NULL)
            }
        } catch (_: Exception) { unavailable }
    }
}
