// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.FileNotFoundException
import org.json.JSONObject

class AudioOpenAccessProvider : ContentProvider() {
    override fun onCreate() = true

    private fun isTrustedCaller(ctx: Context, uid: Int): Boolean {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) return true
        val pm = ctx.packageManager
        val pkgs = pm.getPackagesForUid(uid) ?: return false
        return pkgs.any { pm.checkSignatures("android", it) == PackageManager.SIGNATURE_MATCH }
    }

    private fun isScopeGranted(ctx: Context, uid: Int, scope: String, audit: Boolean = true): Boolean {
        return try {
            val args = JSONObject().put("uid", uid).put("scope", scope)
            if (!audit) args.put("audit", false)
            val res = ctx.contentResolver.call(
                Uri.parse("content://org.agentos.assistant.permissions"),
                "check",
                args.toString(),
                null,
            ) ?: return false
            val raw = res.getString("result") ?: return false
            val verdict = JSONObject(raw)
            verdict.optBoolean("ok", false) && verdict.optBoolean("allowed", false)
        } catch (_: Exception) {
            false
        }
    }

    private fun isControlGranted(ctx: Context, uid: Int): Boolean = isScopeGranted(ctx, uid, "taku.control")

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callerUid = Binder.getCallingUid()
        val appContext = context?.applicationContext
            ?: return envelope(JSONObject().put("ok", false).put("code", "CONFIG_UNAVAILABLE").put("message", "Voice configuration is temporarily unavailable"))
        val identity = Binder.clearCallingIdentity()
        try {
            if (method.startsWith("live/external-")) {
                val audit = method != "live/external-status"
                if (!isTrustedCaller(appContext, callerUid) && !isScopeGranted(appContext, callerUid, "taku.root", audit)) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "External Live requires trusted caller or taku.root grant"))
                }
                val params = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
                val result = when (method) {
                    "live/external-open" -> ExternalLiveCoordinator.open(appContext, params)
                    "live/external-inject" -> ExternalLiveCoordinator.inject(params)
                    "live/external-close" -> ExternalLiveCoordinator.close(params)
                    "live/external-status" -> ExternalLiveCoordinator.status()
                    else -> throw AudioSettings.failure("UNSUPPORTED_OPERATION")
                }
                return envelope(JSONObject().put("ok", true).put("result", result))
            }
            if (method.startsWith("tts/external-")) {
                val audit = method != "tts/external-status"
                if (!isTrustedCaller(appContext, callerUid) && !isScopeGranted(appContext, callerUid, "taku.root", audit)) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "External TTS requires trusted caller or taku.root grant"))
                }
                val params = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
                val result = when (method) {
                    "tts/external-status" -> ExternalFishTts.status()
                    "tts/external-stream" -> ExternalFishTts.openStream(callerUid, params)
                    else -> throw AudioSettings.failure("UNSUPPORTED_OPERATION")
                }
                return envelope(JSONObject().put("ok", true).put("result", result))
            }
            if (method != "settings") throw AudioSettings.failure("UNSUPPORTED_OPERATION")
            if (extras != null && !extras.isEmpty) throw AudioSettings.failure("INVALID_ARGUMENT")
            val command = AudioSettings.decode(arg)
            if (!isTrustedCaller(appContext, callerUid)) {
                // A key replaced by an app would route the user's dictation or Live Talk audio
                // to that app's provider account, so Fal and Gemini keys stay with trusted callers.
                if (command.isCredential) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Voice credential changes require Taku Audio settings"))
                }
                if (!isControlGranted(appContext, callerUid)) {
                    return envelope(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Voice access denied by App Permission Center"))
                }
            }
            val result = AudioSettings.execute(appContext, command)
            return envelope(JSONObject().put("ok", true).put("result", result.toJson()))
        } catch (error: AudioFailure) {
            return envelope(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } catch (error: AudioSettingsFailure) {
            return envelope(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } catch (_: org.json.JSONException) {
            val error = AudioSettings.failure("INVALID_ARGUMENT")
            return envelope(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } catch (_: Exception) {
            val error = AudioSettings.failure("CONFIG_UNAVAILABLE")
            return envelope(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode == "r" && uri.pathSegments.size == 2 && uri.pathSegments[0] == "tts-stream") {
            val callerUid = Binder.getCallingUid()
            return ExternalFishTts.openPipe(uri.lastPathSegment.orEmpty(), callerUid)
        }
        if (uri.path != "/cli/attach" || mode != "rw") {
            throw FileNotFoundException("Unsupported audio URI")
        }
        val callerUid = Binder.getCallingUid()
        if (!AudioSocket.isCallerAuthorized(callerUid)) {
            throw SecurityException("PERMISSION_DENIED")
        }
        val appContext = context?.applicationContext
            ?: throw FileNotFoundException("Audio service unavailable")
        val identity = Binder.clearCallingIdentity()
        try {
            return AudioCliHost.attachPipe(appContext, callerUid)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun envelope(value: JSONObject) = Bundle().apply { putString("result", value.toString()) }
    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException("Use the settings method")
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use the settings method")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use the settings method")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use the settings method")
}
