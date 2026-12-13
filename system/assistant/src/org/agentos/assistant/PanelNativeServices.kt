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
    fun checkSubmit(thread: String, followUp: Boolean) { submissionState(thread, followUp) }

    private fun submissionState(thread: String, followUp: Boolean): JSONObject {
        if (threadState(thread) == "thread-unavailable") throw IOException("SOURCE_THREAD_NOT_FOUND")
        val state = NativeClient.state(thread)
        if (followUp && queuesFollowUps(state)) return state
        if (!state.optBoolean("ready") || state.optString("activeTurnId").isNotEmpty()) throw IOException("THREAD_BUSY")
        val priorId = preferences().getString("task-$thread", "")!!
        if (priorId.matches(Regex("[0-9]+"))) {
            val prior = File(TaskRuntime.TASKS, priorId)
            if (File(prior, "ready").isFile && !File(prior, "done").isFile) throw IOException("THREAD_QUEUED")
        }
        return state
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
    @JvmOverloads
    fun submit(input: JSONObject, ownerText: Boolean = false, authorGrant: LocalAuthorOrigin.Grant? = null): JSONObject {
        var selected: LocalAuthorOrigin.Grant? = null
        return submissions.submit(input.getString("requestId"), input.getString("threadId"), input.getString("text"), {
            val state = submissionState(input.getString("threadId"), false)
            checkScreenshot(input)
            // The broker names the intended engine in the existing preflight, before ready.
            // A T3 or Codex conversation must never be claimed just because a local model exists.
            if (ownerText && state.opt("localAuthorTarget") == true) {
                selected = authorGrant ?: throw IOException("RUNTIME_UNAVAILABLE")
            }
        }, { before -> publish(input, before, selected) })
    }

    fun publish(input: JSONObject, before: TaskRequests.BeforePublish): String = publish(input, before, null)

    private fun publish(input: JSONObject, before: TaskRequests.BeforePublish, authorGrant: LocalAuthorOrigin.Grant?): String {
        val thread = input.getString("threadId")
        val prefs = preferences()
        val options = input.optJSONObject("options")?.let { JSONObject(it.toString()) } ?: JSONObject().also {
            it.put("includeScreenshot", false)
            ComposerOptions.withSubmission(context) { options -> options.apply(prefs, thread, it) }
        }
        if (input.has("options")) options.put("composerRequestId", input.getString("requestId"))
        if (input.optBoolean("requireConfirmation")) options.put("permissionMode", "ask")
        if (input.has("panelUpdate")) options.put("panelUpdate", input.getJSONObject("panelUpdate"))
        if (input.has("panelContext")) options.put("panelContext", input.getString("panelContext"))
        val image = AssistantInvocationCapture.image(context, input)
        try {
            return TaskRequests.submit(input.getString("text"), options.optString("invocationForeground", "Taku Agent"), image, thread, options) { task ->
                before.persist(task)
                authorGrant?.attest(File(TaskRuntime.TASKS, task))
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

/** A per-process, per-policy attestation over private request bytes. The signing key never
 * enters the task. Neither a reservation replay nor a later permission grant can revive it. */
internal object LocalAuthorOrigin {
    private val grants get() = File(TaskRuntime.ROOT, "local-author-policy")
    private val epoch get() = File(TaskRuntime.ROOT, "local-author.epoch")

    class Grant(private val secret: ByteArray, private val version: ByteArray) {
        fun attest(directory: File) {
            // Any failure aborts publication before ready, so no unsigned local text can be routed.
            val request = File(directory, "request.json")
            if (!request.isFile || request.length() !in 1L..128_000L || java.nio.file.Files.isSymbolicLink(request.toPath()))
                throw IOException("RUNTIME_UNAVAILABLE")
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"))
            mac.update(version)
            val proof = java.util.Base64.getEncoder().encodeToString(mac.doFinal(request.readBytes()))
            TaskRequests.write(File(directory, "local-author.origin"), proof)
        }
    }

    /** Called only under the composer monitor, immediately after resolving a new full-mode send. */
    fun capture(thread: String): Grant? {
        return try {
            if (!AgentGatewayProtocol.isUuid(thread) || !epoch.isFile || epoch.length() != 36L ||
                java.nio.file.Files.isSymbolicLink(epoch.toPath())) return null
            val key = epoch.readBytes()
            if (key.size != 36) return null
            val dir = grants
            if (!dir.isDirectory && !dir.mkdir() || java.nio.file.Files.isSymbolicLink(dir.toPath())) return null
            val policy = File(dir, thread)
            if (java.nio.file.Files.isSymbolicLink(policy.toPath())) return null
            if (!policy.exists()) TaskRequests.write(policy, java.util.UUID.randomUUID().toString())
            if (!policy.isFile || policy.length() != 36L) return null
            val token = policy.readBytes()
            if (token.size == 36) Grant(key, token) else null
        } catch (_: Exception) { null }
    }

    /** Remove only affected authorizations before an effective permission change. A later
     * explicit full-mode submission creates a fresh one, even after a full → ask → full ABA. */
    fun revoke(thread: String?, inherits: (String) -> Boolean) {
        if (!epoch.isFile) return
        val dir = grants
        if (!dir.exists()) return
        if (java.nio.file.Files.isSymbolicLink(dir.toPath())) throw IOException("COMPOSER_OPTIONS_WRITE_FAILED")
        val names = when {
            thread == null -> dir.list()?.filter { AgentGatewayProtocol.isUuid(it) && inherits(it) }
                ?: throw IOException("COMPOSER_OPTIONS_WRITE_FAILED")
            AgentGatewayProtocol.isUuid(thread) -> listOf(thread)
            else -> emptyList()
        }
        for (name in names) {
            val policy = File(dir, name)
            if (policy.exists() && !policy.delete()) throw IOException("COMPOSER_OPTIONS_WRITE_FAILED")
        }
    }
}
