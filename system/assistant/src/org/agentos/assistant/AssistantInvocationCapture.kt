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
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.agentos.assistant.InvocationCapturePolicy as Policy
import org.json.JSONArray
import org.json.JSONObject

/**
 * The context of the latest system-assistant invocation (long-press of the side key): the app the user was in and,
 * when allowed, that moment's screenshot. Home names the invocation on every submit from the overlay it opened, and
 * [reserve] adds that context to the message:
 *
 * - the app (`invocationForeground` → the request's `foreground`), latched at `begin` before the overlay opens, on
 *   every message the overlay sends, with or without the screenshot;
 * - the screenshot, as one more image in the message's `attachments[]` (a UUID file in `composer-attachments/`,
 *   like a picked photo: the chat shows it and keeps it as long), once, for the first message;
 * - when the screenshot does not go, why (`invocationScreenshotSkip`, [InvocationCapturePolicy] reasons): a
 *   sensitive app, a protected window (`FLAG_SECURE`), Android's `assist_screenshot_enabled` off, the user's `×`.
 */
internal object AssistantInvocationCapture {
    private const val SCREENSHOT_RETENTION_MS = 60L * 60 * 1000
    /** A fallback capture (`capture`) is only of the wake moment: before the overlay can be up. */
    private const val FALLBACK_MAX_AGE_MS = 1_500L
    private const val FALLBACK_TIMEOUT_MS = 1_500L
    private const val THUMBNAIL_PX = 256
    private data class Invocation(
        val token: String,
        val capturedAt: Long,
        val received: Boolean = false,
        /** The app the user invoked Taku from ([InvocationCapturePolicy.real]), or null when unknown. */
        val foreground: String? = null,
        val image: Bitmap? = null,
        /** The power-key one-shot screenshot; only a submit naming [id] can claim it. */
        val grant: InvocationGrant = InvocationGrant.NONE,
        /** The invoking client's ID for this invocation; a submit naming it may read this capture. */
        val id: String? = null,
        /** Fusion seam (FM-0): the invocation's target as Home described it (FusionTarget JSON), or null. */
        val fusion: String? = null,
        /** Why this invocation keeps no screenshot ([InvocationCapturePolicy] reasons), or null. */
        val skip: String? = null,
        /** The gateway's own Display-0 capture (`capture`), kept until `receive` decides on it. */
        val fallback: Bitmap? = null,
        val fallbackTried: Boolean = false,
    )
    /** The largest `fusion` object a `receive` may carry, serialized. */
    const val FUSION_MAX_BYTES = 2048

    private val lock = Object()
    private var invocation: Invocation? = null
    /** An invocation a message was already sent for before its capture arrived: it forfeits the grant. */
    private var forfeited: String? = null
    /** Screenshots stored for a request that is not persisted yet, so a failed reservation can delete them. */
    private val promoted = HashMap<String, String>()
    private val main = Handler(Looper.getMainLooper())
    private var observingPolicy = false

    /**
     * Drops every invocation screenshot (Android's screenshot setting was turned off). The invocation itself, and
     * the app it was made from, stay: a message sent from its overlay still says where the user was.
     */
    @JvmStatic
    fun clear() = synchronized(lock) { invocation?.let { invocation = withoutScreenshot(it, Policy.SKIP_DISABLED) } }

    private fun withoutScreenshot(current: Invocation, reason: String): Invocation {
        current.fallback?.recycle()
        return current.copy(image = null, fallback = null, grant = InvocationGrant.NONE,
            skip = if (Policy.policySkip(current.skip)) current.skip else reason)
    }

    private fun current(context: Context): Invocation? = synchronized(lock) {
        val current = invocation ?: return null
        if (!screenshotsAllowed(context) && (current.image != null || current.fallback != null || current.grant.available))
            invocation = withoutScreenshot(current, Policy.SKIP_DISABLED)
        val now = invocation!!
        if (SystemClock.elapsedRealtime() - now.capturedAt > JevScreenDecision.MAX_AGE_MS && now.image != null)
            invocation = now.copy(image = null)
        invocation
    }

    fun receive(context: Context, input: JSONObject, extras: Bundle?): JSONObject {
        val descriptor = extras?.getParcelable("capture", ParcelFileDescriptor::class.java)
        return descriptor.use {
            ComposerState.userError(context, android.os.Process.myUid())?.let { throw IOException(it) }
            when (input.optString("operation")) {
                "begin" -> begin(context, input, descriptor)
                "capture" -> {
                    if (!Policy.validCapture(input) || descriptor != null) throw IOException("INVALID_ARGUMENT")
                    capture(context, input.getString("token"))
                }
                "receive" -> handOff(context, input, descriptor)
                else -> throw IOException("INVALID_ARGUMENT")
            }
        }
    }

    private fun begin(context: Context, input: JSONObject, descriptor: ParcelFileDescriptor?): JSONObject {
        if (!InvocationGrant.validBegin(input) || descriptor != null) throw IOException("INVALID_ARGUMENT")
        val id = input.opt("invocationId") as String?
        val at = input.getLong("capturedAt")
        val age = SystemClock.elapsedRealtime() - at
        if (age !in 0..10_000) throw IOException("CAPTURE_EXPIRED")
        observePolicy(context)
        // Latched now, before the overlay can cover the screen: what Home saw, else the top app on Display 0.
        val foreground = Policy.pick(input.optString("foreground"), AssistantCaptureBackend.foreground(context))
        val skip = Policy.skipReason(foreground, screenshotsAllowed(context), null, hasImage = true)
        val current = synchronized(lock) {
            // A grant needs an invocation ID to be claimed by, and is lost to a message sent first.
            val granted = input.optBoolean("autoScreenshot") && id != null && id != forfeited && skip == null
            val current = Invocation(UUID.randomUUID().toString(), at, foreground = foreground,
                grant = if (granted) InvocationGrant(true) else InvocationGrant.NONE, id = id, skip = skip)
            if (id != null && id == forfeited) forfeited = null
            invocation?.fallback?.recycle()
            invocation = current
            lock.notifyAll()
            current
        }
        main.postDelayed({
            synchronized(lock) {
                invocation?.takeIf { it.token == current.token }?.let { invocation = it.copy(image = null) }
            }
        }, JevScreenDecision.MAX_AGE_MS - age + 1)
        return JSONObject().put("token", current.token)
    }

    /**
     * The silent fallback when Android delivered no screenshot: one Display-0 capture of the wake moment, asked by
     * Home before it opens the overlay, and only once Home read the page and found no protected window. Refused for
     * a sensitive or unknown app, with screenshots off, without the one-shot grant, later than [FALLBACK_MAX_AGE_MS],
     * or when Taku's own window is already on top. SurfaceFlinger renders `FLAG_SECURE` layers black in any such
     * capture: protected content is never read, whatever Home reported.
     */
    private fun capture(context: Context, token: String): JSONObject {
        val claimed = synchronized(lock) {
            val current = invocation
            if (current == null || current.token != token || current.received || current.fallbackTried ||
                SystemClock.elapsedRealtime() - current.capturedAt > FALLBACK_MAX_AGE_MS) throw IOException("CAPTURE_EXPIRED")
            invocation = current.copy(fallbackTried = true)
            current
        }
        val skip = Policy.skipReason(claimed.foreground, screenshotsAllowed(context), null, hasImage = true)
            ?: if (claimed.foreground == null || !claimed.grant.available || AssistantCaptureBackend.takuOnTop(context)) Policy.SKIP_UNAVAILABLE else null
        if (skip != null) return JSONObject().put("available", false).put("skip", skip)
        val image = try { displayCapture() } catch (failure: Exception) {
            android.util.Log.w("TakuInvocation", "Display capture unavailable: ${failure.javaClass.simpleName}")
            null
        }
        synchronized(lock) {
            val current = invocation
            if (image == null || current == null || current.token != token || current.received) {
                image?.recycle()
                return JSONObject().put("available", false).put("skip", Policy.SKIP_UNAVAILABLE)
            }
            invocation = current.copy(fallback = image)
        }
        return JSONObject().put("available", true)
    }

    private fun handOff(context: Context, input: JSONObject, descriptor: ParcelFileDescriptor?): JSONObject {
        if (!Policy.validReceive(input, FUSION_MAX_BYTES)) throw IOException("INVALID_ARGUMENT")
        val allowed = screenshotsAllowed(context)
        synchronized(lock) {
            val current = invocation
            if (current == null || current.received || input.getString("token") != current.token ||
                SystemClock.elapsedRealtime() - current.capturedAt > 10_000) throw IOException("CAPTURE_EXPIRED")
            // Home's view of the page wins; the app latched at begin stays when Home knows none (or names Taku).
            val foreground = Policy.pick(input.getString("foreground"), current.foreground)
            val clientSkip = input.optString("skip").ifEmpty { null }
            val refused = Policy.handOffSkip(current.foreground, foreground, allowed, clientSkip)
            val fromGateway = refused == null && descriptor == null && current.fallback != null
            val image = when {
                refused != null -> null
                descriptor != null -> AssistantCaptureBackend.decode(descriptor, false)
                else -> current.fallback
            }
            if (image !== current.fallback) current.fallback?.recycle()
            val skip = refused ?: if (image == null) Policy.SKIP_UNAVAILABLE else null
            val sensitive = skip == Policy.SKIP_SENSITIVE
            invocation = current.copy(
                received = true,
                foreground = foreground,
                image = image,
                fallback = null,
                grant = if (Policy.policySkip(skip)) InvocationGrant.NONE else current.grant,
                fusion = if (sensitive) null else (input.opt("fusion") as? JSONObject)?.toString(),
                skip = skip,
            )
            lock.notifyAll()
            val result = JSONObject().put("available", image != null)
            if (skip != null) result.put("skip", skip)
            // Home has no copy of a screenshot the gateway took itself: the chip's small preview comes with the answer.
            if (fromGateway && image != null) thumbnail(image)?.let { result.put("thumbnail", it) }
            return result
        }
    }

    private fun observePolicy(context: Context) = synchronized(lock) {
        if (observingPolicy) return@synchronized
        context.applicationContext.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("assist_screenshot_enabled"), false, object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) {
                    if (!screenshotsAllowed(context)) clear()
                }
            })
        observingPolicy = true
    }

    fun suggest(context: Context): JSONObject {
        val current = current(context)
        return AssistantCaptureBackend.suggest(context, current?.image,
            current?.capturedAt ?: SystemClock.elapsedRealtime(), current?.foreground ?: Policy.UNKNOWN_FOREGROUND)
    }

    /**
     * Waits (at most [timeoutMs]) for [invocationId]'s capture to reach the gateway. A message the user sends while
     * the capture is still being handed over (a quick release of the side key) then carries it instead of
     * forfeiting it. Called before the submission is reserved, outside every composer lock.
     */
    @JvmStatic
    fun awaitReceived(invocationId: String, timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(lock) {
            while (true) {
                val current = invocation
                if (current != null && current.id == invocationId && current.received) return
                if (invocationId == forfeited) return
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) return
                lock.wait(left)
            }
        }
    }

    /**
     * Removes screenshots that outlived their request (the legacy `screen-<requestId>.png` copies). A steer the
     * runtime accepted directly reads its screenshot as the turn continues, and a request whose delivery is unknown
     * may still be retried, so neither can be deleted the moment it settles; an hour later the accepted steer is done
     * with. A request a conversation is still waiting on keeps its screenshot until it settles (settle/discard).
     * Invocation screenshots stored as message images are kept by [ComposerAttachments.sweep] like any sent image.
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
     * Adds the invocation's context to a submission ([InvocationCapturePolicy.decide]). With [invocationId] (the
     * client's ID for the invocation its composer belongs to) only that invocation's capture is used: the app it was
     * made from always goes (`invocationForeground`); its screenshot goes once its capture has arrived, as one more
     * image in `options.attachments`, unless [includeScreenshot] is false (the user removed it). When the gateway
     * holds another invocation's capture the message goes as plain text and the named invocation loses its automatic
     * screenshot, so a quick send never carries the previous invocation's screen. Without an ID, the latest capture
     * is used only when the composer screenshot switch (`includeScreenshot`) is on.
     *
     * The power-key one-shot screenshot ([InvocationGrant]) is claimed only by a submit naming its invocation, so it
     * stays with the overlay that invocation opened; the agent and the GUI apply the same rule. The claim returns if
     * this request fails before it is sent.
     */
    @JvmOverloads
    fun reserve(context: Context, requestId: String, options: JSONObject, invocationId: String? = null, includeScreenshot: Boolean = true) {
        sweep(context)
        if (invocationId == null && !options.optBoolean("includeScreenshot")) return
        val attachments = options.optJSONArray("attachments") ?: JSONArray().also { options.put("attachments", it) }
        val switchOn = options.optBoolean("includeScreenshot")
        var claimed = false
        // Claim the grant and its image together; a concurrent invocation may replace the capture.
        val (capture, decision) = synchronized(lock) {
            val capture = current(context)
            if (invocationId != null) {
                if (capture == null || capture.id != invocationId) {
                    forfeited = invocationId
                    options.put("includeScreenshot", false)
                    return
                }
                val wanted = capture.grant.claim(requestId) != null || switchOn
                val decision = Policy.decide(capture.received, capture.foreground, capture.image != null, capture.skip,
                    wanted, detached = !includeScreenshot, attachments = attachments.length())
                when {
                    // Sent before its capture arrived, or without it by the user's choice: the grant is spent.
                    !capture.received || !includeScreenshot -> invocation = capture.copy(grant = InvocationGrant.NONE)
                    decision.attach -> capture.grant.claim(requestId)?.let { invocation = capture.copy(grant = it); claimed = true }
                }
                capture to decision
            } else {
                // The composer switch with no invocation named: the latest capture, as before.
                val capture = capture ?: return
                capture to Policy.Decision(Policy.real(capture.foreground),
                    capture.image != null && attachments.length() < Policy.MAX_ATTACHMENTS, null)
            }
        }
        if (invocationId != null) {
            options.put("includeScreenshot", false)
            decision.foreground?.let { options.put("invocationForeground", it) }
            decision.skip?.let { options.put("invocationScreenshotSkip", it) }
        }
        // The switch without an image keeps `includeScreenshot`: the send then stops with SCREENSHOT_UNAVAILABLE.
        if (!decision.attach) return
        val image = capture.image ?: run { if (claimed) release(requestId); return }
        try {
            val entry = ComposerAttachments.storeInvocationImage(context, image)
            val id = File(entry.getString("path")).name
            synchronized(lock) { promoted[requestId] = id }
            attachments.put(entry)
            // The image is one of the message's attachments now: never also the legacy screenshot (`context.png`).
            options.put("includeScreenshot", false).put("invocationAttachment", id)
            decision.foreground?.let { options.put("invocationForeground", it) }
            capture.fusion?.let { options.put("invocationFusion", JSONObject(it)) }
        } catch (failure: Exception) {
            if (claimed) release(requestId)
            throw if (failure is IOException && failure.message == "SCREENSHOT_UNAVAILABLE") failure
                else IOException("SCREENSHOT_UNAVAILABLE", failure)
        }
    }

    /** Returns a grant [requestId] claimed: that request will not be sent. */
    private fun release(requestId: String) = synchronized(lock) {
        invocation?.let { invocation = it.copy(grant = it.grant.release(requestId)) }
    }

    /**
     * Whether the next message from the overlay of the current invocation would carry its
     * screenshot automatically (read through `manageSystemAi` `readComposerScreenshots`).
     */
    @JvmStatic
    fun grantPending(context: Context): Boolean =
        current(context)?.let { it.grant.pending && it.received && it.image != null } ?: false

    /** A request reserved before invocation screenshots became attachments: its `screen-<requestId>.png`. */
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

    /**
     * The delivery of [request] settled. Its screenshot stays a sent image once the runtime accepted or queued the
     * message (the chat shows it, like any picked photo); a message that was not sent deletes it and returns the
     * grant, so a retry attaches the screenshot again.
     */
    fun settle(context: Context, request: JSONObject, receipt: JSONObject) {
        sweep(context)
        val state = receipt.optString("state")
        val requestId = request.getString("requestId")
        synchronized(lock) {
            invocation?.let { invocation = it.copy(grant = it.grant.settle(requestId, state)) }
            promoted.remove(requestId)
        }
        val options = request.optJSONObject("options")
        if (state == "notSent") options?.optString("invocationAttachment")?.takeIf { it.isNotEmpty() }
            ?.let { ComposerAttachments.deleteStored(context, it) }
        if (state == "notSent" || state == "queued" ||
            state == "accepted" && receipt.optJSONObject("result")?.optBoolean("queuedAfterTurn") == true) {
            if (options?.optString("invocationScreenshot") == requestId) screenshotFile(context, requestId).delete()
        }
    }

    /** [requestId] was never reserved (or failed before it was persisted): its screenshot and claim go back. */
    fun discard(context: Context, requestId: String) {
        release(requestId)
        synchronized(lock) { promoted.remove(requestId) }?.let { ComposerAttachments.deleteStored(context, it) }
        screenshotFile(context, requestId).delete()
    }

    private fun screenshotFile(context: Context, id: String): File {
        if (!AgentGatewayProtocol.isUuid(id)) throw IOException("INVALID_REQUEST_ID")
        val root = if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir
        return File(File(root, "composer-attachments"), "screen-$id.png")
    }

    private fun screenshotsAllowed(context: Context): Boolean =
        Settings.Secure.getInt(context.contentResolver, "assist_screenshot_enabled", 1) != 0

    /**
     * One raw frame of Display 0 from `screencap` (this process runs as the system user, which SurfaceFlinger lets
     * capture the display). Secure layers are not captured: SurfaceFlinger draws them black for every such caller.
     */
    private fun displayCapture(): Bitmap? {
        val process = ProcessBuilder("/system/bin/screencap").redirectErrorStream(false).start()
        val watchdog = Thread {
            try { if (!process.waitFor(FALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) process.destroyForcibly() }
            catch (_: InterruptedException) { process.destroyForcibly() }
        }.apply { isDaemon = true; start() }
        try {
            process.outputStream.close()
            val limit = 8192 * 8192 * 4 + 16
            val bytes = ByteArrayOutputStream(16 * 1024 * 1024)
            process.inputStream.use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > limit) return null
                    bytes.write(buffer, 0, count)
                }
            }
            if (!process.waitFor(FALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return null
            val raw = bytes.toByteArray()
            val frame = Policy.rawFrame(raw) ?: return null
            val image = Bitmap.createBitmap(frame[0], frame[1], Bitmap.Config.ARGB_8888)
            image.copyPixelsFromBuffer(ByteBuffer.wrap(raw, frame[2], frame[0] * frame[1] * 4))
            return image
        } finally {
            process.destroy()
            watchdog.interrupt()
        }
    }

    /** A small JPEG (base64) of [image] for the overlay's chip. */
    private fun thumbnail(image: Bitmap): String? = try {
        val scale = THUMBNAIL_PX.toFloat() / maxOf(image.width, image.height)
        val small = if (scale >= 1f) image
            else Bitmap.createScaledBitmap(image, (image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), true)
        try {
            Base64.encodeToString(ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray(), Base64.NO_WRAP)
        } finally { if (small !== image) small.recycle() }
    } catch (_: RuntimeException) { null }
}
