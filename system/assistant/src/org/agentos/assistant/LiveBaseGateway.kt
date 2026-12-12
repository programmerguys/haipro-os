// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.UserManager
import java.io.IOException
import org.json.JSONObject

/** Only this platform service identifies the installed source APK. No path, key, version or
 * requested host state is supplied by the Agent or the UI. Never call back into a booting host
 * on the public-key path. */
internal object LiveBaseGateway {
    private const val HOST = AgentGatewayProtocol.CLIENT_PACKAGE
    private const val HOME = "org.agentos.agent.home-assistant"

    @JvmStatic
    fun request(context: Context, enrollment: Boolean, arg: String?, extras: Bundle?, repair: Boolean = false): JSONObject {
        // Accept exactly the empty argument or an empty object, including JSON whitespace.
        val empty = arg.isNullOrEmpty() || (arg.length <= 256 && arg.filterNot { it in " \t\r\n" }.let {
            it.isEmpty() || it == "{}"
        })
        if (extras != null && !extras.isEmpty || !empty) {
            throw IOException("INVALID_ARGUMENT")
        }
        val users = context.getSystemService(UserManager::class.java)
        if (users?.isUserForeground != true || !users.isUserUnlocked) throw IOException("USER_UNAVAILABLE")
        val pm = context.packageManager
        if (Process.myUid() != Process.SYSTEM_UID ||
            pm.checkSignatures("android", HOST) != PackageManager.SIGNATURE_MATCH ||
            pm.checkSignatures(context.packageName, HOST) != PackageManager.SIGNATURE_MATCH) {
            throw IOException("LIVE_BASE_UNTRUSTED_HOST")
        }
        val info = pm.getApplicationInfo(HOST, 0)
        if (info.uid !in 10000..99999 || !info.enabled) throw IOException("LIVE_BASE_UNTRUSTED_HOST")
        val source = info.sourceDir ?: throw IOException("LIVE_BASE_MISSING")
        val call = JSONObject().put("op", "liveBase").put("apk", source)
            .put("mode", if (enrollment) "trust" else if (repair) "repair" else "bootstrap")
        if (!enrollment) {
            val provider = pm.resolveContentProvider(HOME, 0)
            if (provider?.packageName != HOST || provider.applicationInfo.uid != info.uid) {
                throw IOException("LIVE_BASE_UNTRUSTED_HOST")
            }
            call.put("runtime", runtime(context))
            if (pm.getApplicationInfo(HOST, 0).sourceDir != source) throw IOException("LIVE_BASE_HOST_CHANGED")
        }
        if (!users.isUserForeground || !users.isUserUnlocked) throw IOException("USER_UNAVAILABLE")
        val response = NativeClient.exchange(call, if (enrollment) 1500 else 45_000)
        if (!users.isUserForeground || !users.isUserUnlocked) throw IOException("USER_UNAVAILABLE")
        if (enrollment || !response.optBoolean("ready")) return response
        // The pre-delivery host read cannot confirm a later launch. A committed slot alone
        // does not prove this instance received it or that a watcher is running.
        response.put("ready", false)
        val current = runtime(context)
        val plan = current.optJSONObject("plan")
        if (pm.getApplicationInfo(HOST, 0).sourceDir != source) throw IOException("LIVE_BASE_HOST_CHANGED")
        if (current.optBoolean("autoCutReady") && plan != null && plan.optBoolean("delivered")
            && plan.optBoolean("committed") && plan.opt("buildId") == response.getString("effectiveBuildId")
            && current.getJSONArray("trustedKeys").let { ids ->
                (0 until ids.length()).any { ids.opt(it) == response.getString("keyId") }
            }) response.put("ready", true)
        return response
    }

    private fun runtime(context: Context): JSONObject {
        val reply = context.contentResolver.call(Uri.parse("content://$HOME"), "livecap/runtime", "{}", null)
        val result = JSONObject(reply?.getString("result") ?: "{}")
        val host = result.optJSONObject("result")
        if (!result.optBoolean("ok") || host?.optString("schema") != "haipro.live-runtime/1" ||
            host.optString("state") != "loaded") throw IOException("LIVE_BASE_HOST_UNAVAILABLE")
        return host
    }
}
