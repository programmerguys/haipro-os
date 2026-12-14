// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.agentos.agent.bridge.regions.RegionPublisher
import org.agentos.agent.bridge.systemcode.SystemPrograms
import org.json.JSONObject

/** The same authenticated entry for the phone Agent and the developer shell. */
class SystemCodeProvider : ContentProvider() {
  override fun onCreate() = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    fun reply(data: JSONObject) = Bundle().apply { putString("result", data.toString()) }
    fun error(code: String) = reply(JSONObject().put("ok", false).put("code", code))
    val ctx = context?.applicationContext ?: return error("NOT_READY")
    val uid = Binder.getCallingUid()
    val assistant = method == "agyContext" || method == "invokeOwner" || method == "withdrawOwner"
    val island = method == "invokeIsland" || method == "withdrawIsland"
    if (assistant && (uid != android.os.Process.SYSTEM_UID ||
          runCatching { callingPackage }.getOrNull() != "org.agentos.assistant")) return error("PERMISSION_DENIED")
    if (island && !runCatching {
        val pkg = "com.android.systemui"
        val pm = ctx.packageManager
        val app = pm.getApplicationInfo(pkg, 0)
        uid in 1..99999 && callingPackage == pkg && app.uid == uid &&
          app.flags and ApplicationInfo.FLAG_SYSTEM != 0 &&
          pm.checkSignatures("android", pkg) == PackageManager.SIGNATURE_MATCH
      }.getOrDefault(false)) return error("PERMISSION_DENIED")
    if (!TakuCallerAccess.isAllowed(ctx, uid, "taku.root")) return error("PERMISSION_DENIED")
    if ((arg?.length ?: 0) > 65536) return error("ARG_TOO_LARGE")
    val token = Binder.clearCallingIdentity()
    try {
      val body = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
      if (method == "agyContext") {
        return reply(JSONObject().put("ok", true).put("result", SystemPrograms.agyContext(ctx, body)))
      }
      if (assistant || island) {
        if ((arg?.toByteArray()?.size ?: 0) > 32768) return error("ARG_TOO_LARGE")
        val session = extras?.getBinder("session") ?: return error("NO_SESSION")
        val result = SystemPrograms.invokeOwner(ctx, session, extras.getLong("sequence"), body, method)
        return reply(JSONObject().put("ok", true).put("result", result))
      }
      val origin = if ((method == "apply" || method == "probe") && !TakuCallerAccess.isTrusted(ctx, uid))
        RegionPublisher.capture(ctx, uid) else null
      val result = SystemPrograms.call(ctx, method, body, origin)
      return reply(JSONObject().put("ok", true).put("result", result))
    } catch (e: Exception) {
      return error(when (e) {
        is org.json.JSONException -> "BAD_JSON"
        is java.util.concurrent.TimeoutException, is InterruptedException -> "PENDING_CHECK_STATUS"
        else -> e.message?.takeIf { it.matches(Regex("[A-Z0-9_]{2,64}")) } ?: "PROGRAM_FAILED"
      })
    } finally { Binder.restoreCallingIdentity(token) }
  }

  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
