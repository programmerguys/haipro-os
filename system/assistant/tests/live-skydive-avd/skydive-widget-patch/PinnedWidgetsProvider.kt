package org.agentos.agent.home.panels

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.agentos.agent.home.TakuCallerAccess
import org.json.JSONObject

/**
 * Local IPC bridge for pinning floating widget cards into Home's Panels board:
 *   content://org.agentos.agent.pinned-panels
 *
 * Allowed callers: root, system, adb shell, TakuAgent itself, platform-signed apps,
 * and the LiveFloat QA overlay host (`org.haipro.liveos.floatqa`).
 */
class PinnedWidgetsProvider : ContentProvider() {
  override fun onCreate() = true

  private fun isAllowed(callerUid: Int): Boolean {
    val ctx = context ?: return false
    if (TakuCallerAccess.isTrusted(ctx, callerUid)) return true
    val pkgs = ctx.packageManager.getPackagesForUid(callerUid) ?: return false
    return pkgs.any { it == FLOAT_HOST_PKG }
  }

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    val callerUid = Binder.getCallingUid()
    val ctx = context
    if (ctx == null || !isAllowed(callerUid)) {
      return reply(JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Caller is not allowed to access pinned panels"))
    }
    val identity = Binder.clearCallingIdentity()
    try {
      val store = PinnedWidgetsStore.get(ctx)
      val payload = runCatching { if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg) }.getOrNull()
        ?: return reply(JSONObject().put("ok", false).put("code", "INVALID_JSON").put("message", "Expected JSON object argument"))
      val result = when (method) {
        "list" -> JSONObject().put("ok", true).put("items", store.listJson())
        "pin", "upsert" -> {
          val saved = store.upsert(payload)
            ?: return reply(JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", "Pin payload requires id"))
          JSONObject().put("ok", true).put("item", saved.toJson())
        }
        "updateValue" -> {
          val id = payload.optString("id").trim()
          val value = payload.optDouble("value", payload.optDouble("p", Double.NaN))
          if (id.isEmpty() || !value.isFinite()) {
            return reply(JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", "Requires id and numeric value"))
          }
          val ok = store.updateValue(id, value)
          JSONObject().put("ok", ok)
        }
        "unpin" -> {
          val id = payload.optString("id").trim()
          if (id.isEmpty()) {
            return reply(JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", "Requires id"))
          }
          val removed = store.unpin(id)
          JSONObject().put("ok", true).put("removed", removed)
        }
        "clear" -> {
          store.clear()
          JSONObject().put("ok", true)
        }
        else -> JSONObject().put("ok", false).put("code", "UNKNOWN_METHOD").put("message", "Unknown method $method")
      }
      return reply(result)
    } finally {
      Binder.restoreCallingIdentity(identity)
    }
  }

  private fun reply(json: JSONObject) = Bundle().apply { putString("result", json.toString()) }

  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
    throw UnsupportedOperationException("Use content call")
  override fun getType(uri: Uri) = "application/json"
  override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use content call")
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("Use content call")
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("Use content call")

  private companion object {
    const val FLOAT_HOST_PKG = "org.haipro.liveos.floatqa"
  }
}
