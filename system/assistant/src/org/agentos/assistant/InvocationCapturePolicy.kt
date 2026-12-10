package org.agentos.assistant

import org.agentos.lab.SensitiveAppPolicy
import org.json.JSONObject

/**
 * The pure rules of a system-assistant invocation's context ([AssistantInvocationCapture]): which app the user
 * was in, whether the wake-moment screenshot may ride on the first message, and why not when it does not.
 * No Android here, so every rule tests on the host JVM.
 *
 * The foreground app is latched at `begin` (before the overlay can take the screen) and is part of every message
 * the invocation's overlay sends, with or without the screenshot. The screenshot never is when the app is a
 * sensitive one ([SensitiveAppPolicy]), the window is protected (`FLAG_SECURE`, reported as `isAssistBlocked`),
 * Android's `assist_screenshot_enabled` is 0, or the user removed it; the message then names the reason.
 */
internal object InvocationCapturePolicy {
    /** What a capture without a known app says; never sent as the message's foreground. */
    const val UNKNOWN_FOREGROUND = "Current app"
    const val FOREGROUND_MAX = 512

    const val SKIP_SENSITIVE = "sensitive_app"
    const val SKIP_SECURE = "flag_secure"
    const val SKIP_DISABLED = "screenshot_disabled"
    const val SKIP_DETACHED = "user_detached"
    /** Android delivered no screenshot (and no safe fallback capture was possible), or it arrived too late. */
    const val SKIP_UNAVAILABLE = "unavailable"
    /** The message already carries the most attachments a turn takes. */
    const val SKIP_LIMIT = "attachment_limit"
    @JvmField val SKIP_REASONS = setOf(SKIP_SENSITIVE, SKIP_SECURE, SKIP_DISABLED, SKIP_DETACHED, SKIP_UNAVAILABLE, SKIP_LIMIT)
    /** What the Home app may report in `receive.skip`: what only it can see. */
    @JvmField val CLIENT_SKIPS = setOf(SKIP_SECURE, SKIP_UNAVAILABLE)

    /** The most attachments one turn takes (`ComposerInput.turnParams`). */
    const val MAX_ATTACHMENTS = 8
    /** `attachments[]` entries the gateway added for an invocation screenshot carry this `source`. */
    const val ATTACHMENT_SOURCE = "invocation"

    /**
     * The `attachments[]` entry of an invocation screenshot stored at [path]: the `{path, name, mime, size}` every
     * picked photo has, plus `source` so the gateway can tell it from the draft's own attachments.
     */
    @JvmStatic
    fun attachment(path: String, size: Long): JSONObject = JSONObject().put("path", path).put("name", "screenshot.png")
        .put("mime", "image/png").put("size", size).put("source", ATTACHMENT_SOURCE)

    /** Taku's own apps: the overlay, Home and the gateway are never the app the user invoked Taku from. */
    private val SELF = setOf("org.agentos.agent", "org.agentos.assistant")

    /** [foreground] when it names another app (a component like `pkg/.Activity`, or a package); else null. */
    @JvmStatic
    fun real(foreground: String?): String? {
        val value = foreground?.trim() ?: return null
        if (value.isEmpty() || value.length > FOREGROUND_MAX) return null
        val pkg = SensitiveAppPolicy.packageFromForeground(value)
        return if (pkg.isEmpty() || pkg in SELF) null else value
    }

    /** The first candidate that names a real app, in order of trust. */
    @JvmStatic
    fun pick(vararg candidates: String?): String? = candidates.firstNotNullOfOrNull { real(it) }

    @JvmStatic
    fun sensitive(foreground: String?): Boolean = foreground != null && SensitiveAppPolicy.isSensitiveForeground(foreground)

    /**
     * Why the capture of an invocation in [foreground] keeps no image, or null when it may keep [hasImage]'s.
     * [clientSkip] (what Home saw: a protected window, or no capture it could hand over) always wins over an image.
     */
    @JvmStatic
    fun skipReason(foreground: String?, screenshotsAllowed: Boolean, clientSkip: String?, hasImage: Boolean): String? = when {
        sensitive(foreground) -> SKIP_SENSITIVE
        clientSkip == SKIP_SECURE -> SKIP_SECURE
        !screenshotsAllowed -> SKIP_DISABLED
        clientSkip != null -> clientSkip
        !hasImage -> SKIP_UNAVAILABLE
        else -> null
    }

    /**
     * Why the capture handed over at `receive` keeps no image ([skipReason] for Home's [foreground]). A sensitive
     * app [latched] at `begin` still refuses it when Home names another app: the screenshot shows the whole
     * display, so in split screen (or after a focus change while the overlay opened) the sensitive app is on it.
     */
    @JvmStatic
    fun handOffSkip(latched: String?, foreground: String?, screenshotsAllowed: Boolean, clientSkip: String?): String? =
        if (sensitive(latched)) SKIP_SENSITIVE else skipReason(foreground, screenshotsAllowed, clientSkip, hasImage = true)

    /** Reasons that hold for the invocation whether or not a screenshot was asked for (they are the user's policy). */
    @JvmStatic
    fun policySkip(reason: String?): Boolean = reason == SKIP_SENSITIVE || reason == SKIP_SECURE || reason == SKIP_DISABLED

    private val RECEIVE_FIELDS = setOf("operation", "token", "foreground", "fusion", "skip")

    /**
     * `assistInvocation` `receive`: `{operation, token, foreground, fusion?, skip?}`; `foreground` at most 512 chars,
     * `fusion` an object of at most [fusionMaxBytes] serialized, `skip` one of [CLIENT_SKIPS].
     */
    @JvmStatic
    fun validReceive(input: JSONObject, fusionMaxBytes: Int): Boolean {
        if (!input.keys().asSequence().all(RECEIVE_FIELDS::contains)) return false
        if (input.opt("token") !is String) return false
        val foreground = input.opt("foreground") as? String ?: return false
        if (foreground.length > FOREGROUND_MAX) return false
        if (input.has("fusion")) {
            val fusion = input.opt("fusion") as? JSONObject ?: return false
            if (fusion.toString().toByteArray(Charsets.UTF_8).size > fusionMaxBytes) return false
        }
        if (input.has("skip") && input.opt("skip") !in CLIENT_SKIPS) return false
        return true
    }

    /** `assistInvocation` `capture` (the silent fallback): `{operation, token}`. */
    @JvmStatic
    fun validCapture(input: JSONObject): Boolean =
        input.length() == 2 && input.opt("operation") == "capture" && input.opt("token") is String

    /** What a submission takes from its invocation's capture. */
    data class Decision(
        /** The app the user invoked Taku from, for the request's `foreground`; null when none is known. */
        val foreground: String?,
        /** The screenshot is attached as one of the message's images. */
        val attach: Boolean,
        /** Why the screenshot is not attached, for `invocationScreenshotSkip`; null when attached or never due. */
        val skip: String?,
    )

    /**
     * The decision for a submission that named its invocation, whose capture is [received] (or not yet), latched
     * [foreground], kept an image ([hasImage]) or recorded [captureSkip]. [wanted]: the screenshot is due (the
     * invocation's one-shot grant is claimable, or the composer switch is on). [detached]: the user removed it.
     * [attachments]: what the message carries already.
     */
    @JvmStatic
    fun decide(received: Boolean, foreground: String?, hasImage: Boolean, captureSkip: String?, wanted: Boolean,
               detached: Boolean, attachments: Int): Decision {
        val app = real(foreground)
        return when {
            // Too late for the capture: the latched app still goes, the screenshot does not.
            !received -> Decision(app, false, if (wanted && !detached) SKIP_UNAVAILABLE else if (detached) SKIP_DETACHED else null)
            policySkip(captureSkip) -> Decision(app, false, captureSkip)
            detached -> Decision(app, false, SKIP_DETACHED)
            !wanted -> Decision(app, false, null)
            !hasImage -> Decision(app, false, captureSkip ?: SKIP_UNAVAILABLE)
            attachments >= MAX_ATTACHMENTS -> Decision(app, false, SKIP_LIMIT)
            else -> Decision(app, true, null)
        }
    }

    /**
     * The size of a raw `screencap` frame (no `-p`): a little-endian header of width, height, pixel format (and,
     * since Android 9, the dataspace), then `width × height` RGBA/RGBX pixels. Returns `[width, height, offset]`,
     * or null for anything else (other pixel formats, truncated or oversized frames).
     */
    @JvmStatic
    fun rawFrame(bytes: ByteArray, length: Int = bytes.size): IntArray? {
        if (length < 16) return null
        fun int(at: Int) = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or ((bytes[at + 3].toInt() and 0xff) shl 24)
        val width = int(0)
        val height = int(4)
        val format = int(8)
        // PIXEL_FORMAT_RGBA_8888 (1) and RGBX_8888 (2): four bytes a pixel, the layout an ARGB_8888 bitmap copies.
        if (format != 1 && format != 2) return null
        if (width !in 1..8192 || height !in 1..8192) return null
        val pixels = width.toLong() * height * 4
        if (pixels > 16_777_216L * 4) return null
        for (header in intArrayOf(16, 12)) if (length.toLong() == header + pixels) return intArrayOf(width, height, header)
        return null
    }
}
