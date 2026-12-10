package org.agentos.assistant

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import org.agentos.lab.SensitiveAppPolicy
import org.json.JSONArray
import org.json.JSONObject

internal object AssistantInvocationCapture {
    private const val SCREENSHOT_RETENTION_MS = 60L * 60 * 1000
    private data class Invocation(
        val token: String,
        val capturedAt: Long,
        val received: Boolean = false,
        val foreground: String = "Current app",
        val image: Bitmap? = null,
        /** The power-key one-shot screenshot; only a submit naming [id] can claim it. */
        val grant: InvocationGrant = InvocationGrant.NONE,
        /** The invoking client's ID for this invocation; a submit naming it may read this capture. */
        val id: String? = null,
        /** Fusion seam (FM-0): the invocation's target as Home described it (FusionTarget JSON), or null. */
        val fusion: String? = null,
    )
    /** The largest `fusion` object a `receive` may carry, serialized. */
    const val FUSION_MAX_BYTES = 2048

    private var invocation: Invocation? = null
    /** An invocation a message was already sent for before its capture arrived: it forfeits the grant. */
    private var forfeited: String? = null
    private val main = Handler(Looper.getMainLooper())
    private var observingPolicy = false

    @JvmStatic
    @Synchronized
    fun clear() { invocation = null }

    @Synchronized
    private fun current(context: Context): Invocation? {
        if (!screenshotsAllowed(context)) clear()
        val current = invocation ?: return null
        if (SystemClock.elapsedRealtime() - current.capturedAt > JevScreenDecision.MAX_AGE_MS && current.image != null)
            invocation = current.copy(image = null)
        return invocation
    }

    @Synchronized
    fun receive(context: Context, input: JSONObject, extras: Bundle?): JSONObject {
        val descriptor = extras?.getParcelable("capture", ParcelFileDescriptor::class.java)
        return descriptor.use {
            ComposerState.userError(context, android.os.Process.myUid())?.let { throw IOException(it) }
            when (input.optString("operation")) {
                "begin" -> {
                    if (!InvocationGrant.validBegin(input) || descriptor != null) throw IOException("INVALID_ARGUMENT")
                    val id = input.opt("invocationId") as String?
                    val at = input.getLong("capturedAt")
                    val age = SystemClock.elapsedRealtime() - at
                    if (age !in 0..10_000) throw IOException("CAPTURE_EXPIRED")
                    if (!observingPolicy) {
                        context.applicationContext.contentResolver.registerContentObserver(
                            Settings.Secure.getUriFor("assist_screenshot_enabled"), false, object : ContentObserver(main) {
                                override fun onChange(selfChange: Boolean) {
                                    if (!screenshotsAllowed(context)) clear()
                                }
                            })
                        observingPolicy = true
                    }
                    // A grant needs an invocation ID to be claimed by, and is lost to a message sent first.
                    val granted = input.optBoolean("autoScreenshot") && id != null && id != forfeited
                    val current = Invocation(UUID.randomUUID().toString(), at,
                        grant = if (granted) InvocationGrant(true) else InvocationGrant.NONE, id = id)
                    if (id != null && id == forfeited) forfeited = null
                    invocation = current
                    main.postDelayed({
                        synchronized(this) {
                            invocation?.takeIf { it.token == current.token }?.let { invocation = it.copy(image = null) }
                        }
                    }, JevScreenDecision.MAX_AGE_MS - age + 1)
                    JSONObject().put("token", current.token)
                }
                "receive" -> {
                    // A fourth key is allowed only as `fusion` (Fusion FM-0): an object of at most 2048 bytes.
                    val fusion = input.opt("fusion")
                    val keys = if (input.has("fusion")) 4 else 3
                    if (input.length() != keys || input.opt("token") !is String || input.opt("foreground") !is String ||
                        input.getString("foreground").length > 512 ||
                        (input.has("fusion") && (fusion !is JSONObject ||
                            fusion.toString().toByteArray(Charsets.UTF_8).size > FUSION_MAX_BYTES))) throw IOException("INVALID_ARGUMENT")
                    val current = invocation
                    if (current == null || current.received || input.getString("token") != current.token ||
                        SystemClock.elapsedRealtime() - current.capturedAt > 10_000) throw IOException("CAPTURE_EXPIRED")
                    invocation = current.copy(received = true)
                    val foreground = input.getString("foreground")
                    val sensitive = SensitiveAppPolicy.isSensitiveForeground(foreground)
                    val image = if (!sensitive && screenshotsAllowed(context)) descriptor?.let { AssistantCaptureBackend.decode(it, false) } else null
                    invocation = current.copy(
                        received = true,
                        foreground = foreground,
                        image = image,
                        grant = if (sensitive) InvocationGrant.NONE else current.grant,
                        fusion = if (sensitive) null else (fusion as? JSONObject)?.toString(),
                    )
                    JSONObject().put("available", image != null)
                }
                else -> throw IOException("INVALID_ARGUMENT")
            }
        }
    }

    fun suggest(context: Context): JSONObject {
        val current = current(context)
        return AssistantCaptureBackend.suggest(context, current?.image,
            current?.capturedAt ?: SystemClock.elapsedRealtime(), current?.foreground ?: "Current app")
    }

    /**
     * Removes screenshots that outlived their request. A steer the runtime accepted directly reads
     * its screenshot as the turn continues, and a request whose delivery is unknown may still be
     * retried, so neither can be deleted the moment it settles; an hour later the accepted steer
     * is done with. A request a conversation is still waiting on keeps its screenshot until it
     * settles (settle/discard), however long that takes. A screenshot of the user's screen must
     * not stay on disk indefinitely otherwise.
     */
    fun sweep(context: Context) {
        val cutoff = System.currentTimeMillis() - SCREENSHOT_RETENTION_MS
        val waiting = ComposerState.pendingRequestIds(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE))
            .mapTo(HashSet()) { "screen-$it.png" }
        val attachmentsDir = File(if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir, "composer-attachments")
        attachmentsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("screen-") && file.name !in waiting && file.lastModified() < cutoff) file.delete()
        }
    }

    /**
     * Adds the invocation screenshot to a submission. With [invocationId] (the client's ID for the
     * invocation its composer belongs to) only that invocation's received capture is used: until
     * its capture has arrived, or when the gateway holds another invocation's, the message goes as
     * plain text and the invocation loses its automatic screenshot, so a quick send never carries
     * the previous invocation's screen. Without it, the latest capture is used only when the
     * composer screenshot switch (`includeScreenshot`) is on.
     *
     * The power-key one-shot screenshot ([InvocationGrant]) is claimed only by a submit naming its
     * invocation, so it stays with the overlay that invocation opened; the agent and the GUI apply
     * the same rule. The claim returns if this request fails before it is sent.
     */
    fun reserve(context: Context, requestId: String, options: JSONObject, invocationId: String? = null) {
        sweep(context)
        if (invocationId == null && !options.optBoolean("includeScreenshot")) return
        var claimed = false
        // Claim the grant and its image together; a concurrent invocation may replace the capture.
        val current = synchronized(this) {
            val capture = current(context)
            if (invocationId != null && (capture == null || capture.id != invocationId || !capture.received)) {
                if (capture?.id == invocationId) invocation = capture!!.copy(grant = InvocationGrant.NONE)
                else forfeited = invocationId
                options.put("includeScreenshot", false)
                return
            }
            if (capture == null) return
            if (invocationId != null) capture.grant.claim(requestId)?.let { invocation = capture.copy(grant = it); claimed = true }
            capture
        }
        if (!options.optBoolean("includeScreenshot") && !claimed) return
        val image = current.image
        if (image == null) {
            if (claimed) release(requestId)
            return
        }
        val file = screenshotFile(context, requestId)
        try {
            val root = file.parentFile!!
            if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) throw IOException("SCREENSHOT_UNAVAILABLE")
            FileOutputStream(file).use { output ->
                if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("SCREENSHOT_UNAVAILABLE")
                output.fd.sync()
            }
            options.put("includeScreenshot", true)
            options.put("invocationScreenshot", requestId).put("invocationForeground", current.foreground)
            current.fusion?.let { options.put("invocationFusion", JSONObject(it)) }
        } catch (failure: Exception) {
            file.delete()
            if (claimed) release(requestId)
            throw if (failure is IOException && failure.message == "SCREENSHOT_UNAVAILABLE") failure
                else IOException("SCREENSHOT_UNAVAILABLE", failure)
        }
    }

    /** Returns a grant [requestId] claimed: that request will not be sent. */
    @Synchronized
    private fun release(requestId: String) {
        invocation?.let { invocation = it.copy(grant = it.grant.release(requestId)) }
    }

    /**
     * Whether the next message from the overlay of the current invocation would carry its
     * screenshot automatically (read through `manageSystemAi` `readComposerScreenshots`).
     */
    @JvmStatic
    @Synchronized
    fun grantPending(context: Context): Boolean =
        current(context)?.let { it.grant.pending && it.received && it.image != null } ?: false

    fun check(context: Context, request: JSONObject) {
        val options = request.optJSONObject("options") ?: return
        if (!options.optBoolean("includeScreenshot")) return
        val id = options.optString("invocationScreenshot")
        if (id != request.getString("requestId") || !AgentGatewayProtocol.isUuid(id) || !screenshotsAllowed(context))
            throw IOException("SCREENSHOT_UNAVAILABLE")
        val file = screenshotFile(context, id)
        if (!file.isFile || !file.canRead() || file.length() == 0L) throw IOException("SCREENSHOT_UNAVAILABLE")
    }

    fun image(context: Context, request: JSONObject): Bitmap? {
        check(context, request)
        val options = request.optJSONObject("options") ?: return null
        if (!options.optBoolean("includeScreenshot")) return null
        return BitmapFactory.decodeFile(screenshotFile(context, request.getString("requestId")).path)
            ?: throw IOException("SCREENSHOT_UNAVAILABLE")
    }

    fun append(context: Context, request: JSONObject, input: JSONArray) {
        check(context, request)
        if (request.optJSONObject("options")?.optBoolean("includeScreenshot") == true)
            input.put(JSONObject().put("type", "localImage").put("path", screenshotFile(context, request.getString("requestId")).path))
    }

    fun settle(context: Context, request: JSONObject, receipt: JSONObject) {
        sweep(context)
        val state = receipt.optString("state")
        synchronized(this) {
            invocation?.let { invocation = it.copy(grant = it.grant.settle(request.getString("requestId"), state)) }
        }
        if (state == "notSent" || state == "queued" ||
            state == "accepted" && receipt.optJSONObject("result")?.optBoolean("queuedAfterTurn") == true) {
            if (request.optJSONObject("options")?.optString("invocationScreenshot") == request.getString("requestId"))
                discard(context, request.getString("requestId"))
        }
    }

    fun discard(context: Context, requestId: String) {
        release(requestId)
        screenshotFile(context, requestId).delete()
    }

    private fun screenshotFile(context: Context, id: String): File {
        if (!AgentGatewayProtocol.isUuid(id)) throw IOException("INVALID_REQUEST_ID")
        val root = if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir
        return File(File(root, "composer-attachments"), "screen-$id.png")
    }

    private fun screenshotsAllowed(context: Context): Boolean =
        Settings.Secure.getInt(context.contentResolver, "assist_screenshot_enabled", 1) != 0
}
