package org.agentos.assistant

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import org.json.JSONObject

internal object AssistantAccounts {
    private const val MAX_KEY_BYTES = 16_384

    @JvmStatic
    fun accountView(): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress("taku-agent-account"))
        val peerUid = socket.peerCredentials.uid
        if (peerUid != 0 && peerUid != Process.SYSTEM_UID) throw IOException("ACCOUNT_UNAVAILABLE")
        socket.soTimeout = 3000
        val bytes = socket.inputStream.readNBytes(32_769)
        if (bytes.size > 32_768) throw IOException("ACCOUNT_UNAVAILABLE")
        JSONObject(bytes.toString(Charsets.UTF_8))
    }

    /**
     * [challenge] says whether this caller may read a pending sign-in's one-time code and
     * authorization page: the settings screen and the on-device Agent, never a third-party app.
     */
    @JvmStatic
    fun command(context: Context, method: String, input: JSONObject, extras: Bundle?, challenge: Boolean): JSONObject = when (method) {
        "accounts/read" -> { PanelProtocol.exact(input, emptySet()); status() }
        "accounts/refresh" -> { PanelProtocol.exact(input, emptySet()); refresh(); status() }
        // Gemini through Taku's own `agy acp`; see AgyGemini in the broker.
        "accounts/agyRead" -> { PanelProtocol.exact(input, emptySet()); agy(JSONObject().put("action", "read"), challenge) }
        "accounts/agyRefresh" -> { PanelProtocol.exact(input, emptySet()); agy(JSONObject().put("action", "refresh"), challenge) }
        "accounts/agySignIn" -> { PanelProtocol.exact(input, emptySet()); agy(JSONObject().put("action", "signIn"), challenge) }
        "accounts/agyCancel" -> { PanelProtocol.exact(input, emptySet()); agy(JSONObject().put("action", "signInCancel"), challenge) }
        "accounts/agyCode" -> {
            PanelProtocol.exact(input, setOf("code"))
            val request = JSONObject().put("action", "signInCode").put("code", secret(input, "code", extras))
            try { agy(request, challenge) } finally { request.remove("code") }
        }
        "accounts/agyUse" -> {
            PanelProtocol.exact(input, setOf("model"))
            val model = if (input.has("model")) input.getString("model") else ""
            if (model.isNotEmpty() && !model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) throw IOException("INVALID_ARGUMENT")
            agy(JSONObject().put("action", "use").put("model", model), challenge)
        }
        else -> throw IOException("UNKNOWN_METHOD")
    }

    /** Known failure codes of the broker's agyGemini op; anything else is reported generically. */
    private val agyErrors = setOf("AGY_NOT_INSTALLED", "AGY_BINARY_UNTRUSTED", "AGY_SIGN_IN_REQUIRED", "AGY_STATUS_CHECKING", "AGY_UNAVAILABLE",
        "AGY_MODEL_UNAVAILABLE", "SIGN_IN_NOT_PENDING", "SECRET_EMPTY", "INVALID_CREDENTIAL", "INVALID_ARGUMENT")

    /**
     * The Gemini (agy) view. While a sign-in waits for its code, a caller allowed the [challenge]
     * also gets Google's sign-in page (accounts.google.com only); others see the phase alone.
     */
    private fun agy(request: JSONObject, challenge: Boolean): JSONObject {
        val view = try { NativeClient.exchange(request.put("op", "agyGemini")) }
        catch (problem: Exception) {
            val code = problem.message.orEmpty()
            throw IOException(agyErrors.firstOrNull { code.contains(it) } ?: when {
                code.contains("Tasks are still running") -> "TASKS_RUNNING"
                else -> "AGY_OPERATION_FAILED"
            })
        }
        val signIn = view.optJSONObject("signIn") ?: JSONObject()
        val url = signIn.optString("url")
        signIn.put("url", if (challenge && signIn.optString("phase") == "pending" && googleSignIn(url)) url else "")
        return view.put("signIn", signIn)
    }

    private fun googleSignIn(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.encodedAuthority == "accounts.google.com" && uri.encodedUserInfo == null
    }

    /**
     * A secret supplied either as a regular read-only UTF-8 file descriptor in
     * `extras["credential"]`, which keeps it out of the caller's argument string, or in [field].
     */
    @JvmStatic
    fun secret(input: JSONObject, field: String, extras: Bundle?): String {
        val supplied = credentialText(extras)
        return when {
            input.has(field) -> {
                if (supplied != null) throw IOException("KEY_SOURCE_AMBIGUOUS")
                input.remove(field) as? String ?: throw IOException("INVALID_CREDENTIAL")
            }
            else -> supplied ?: throw IOException("KEY_SOURCE_REQUIRED")
        }
    }

    /** The UTF-8 text of the descriptor in `extras["credential"]`, or null when there is none. */
    fun credentialText(extras: Bundle?): String? =
        extras?.getParcelable("credential", ParcelFileDescriptor::class.java)?.let(::readKey)

    private fun readKey(descriptor: ParcelFileDescriptor): String =
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            val mode = Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
            if (mode != OsConstants.O_RDONLY) throw IOException("KEY_SOURCE_NOT_READ_ONLY")
            val stat = Os.fstat(descriptor.fileDescriptor)
            if (!OsConstants.S_ISREG(stat.st_mode)) throw IOException("KEY_SOURCE_NOT_REGULAR")
            if (stat.st_size > MAX_KEY_BYTES) throw IOException("KEY_TOO_LARGE")
            val bytes = stream.readNBytes(MAX_KEY_BYTES + 1)
            try {
                if (bytes.size > MAX_KEY_BYTES) throw IOException("KEY_TOO_LARGE")
                bytes.toString(Charsets.UTF_8)
            } finally { bytes.fill(0) }
        }

    fun refresh() { TaskRequests.control("account/read", JSONObject()) }

    /** The account the assistant runs on (the Gemini sign-in of agy): connection, phase and kind. */
    private fun status(): JSONObject {
        val view = accountView()
        return JSONObject().put("connected", view.getBoolean("connected")).put("phase", view.optString("phase"))
            .put("kind", view.optString("kind")).put("plan", view.optString("plan"))
    }
}
