package org.agentos.agent.bridge.regions

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import org.agentos.agent.bridge.hotbundle.sha256Hex
import org.json.JSONObject

/** A grant at publication time is not a permanent delegation. The app, not its source code,
 * supplies this binding. Platform/shell programs use the original trusted record format. */
object RegionPublisher {
  fun capture(context: Context, uid: Int): JSONObject {
    val pm = context.packageManager
    val names = requireNotNull(pm.getPackagesForUid(uid)) { "PERMISSION_DENIED" }.sorted()
    require(names.isNotEmpty()) { "PERMISSION_DENIED" }
    val signers = names.joinToString("|") { pkg ->
      val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
      val signatures = requireNotNull(info.signingInfo?.apkContentsSigners) { "PERMISSION_DENIED" }
      require(signatures.isNotEmpty()) { "PERMISSION_DENIED" }
      pkg + ":" + signatures.map { sha256Hex(it.toByteArray()) }.sorted().joinToString(",")
    }
    return JSONObject().put("uid", uid).put("identity", sha256Hex(signers.toByteArray()))
  }

  fun granted(context: Context, uid: Int, scope: String): Boolean = runCatching {
    val result = context.contentResolver.call(Uri.parse("content://org.agentos.assistant.permissions"),
      "check", JSONObject().put("uid", uid).put("scope", scope).toString(), null)
    val json = JSONObject(requireNotNull(result?.getString("result")))
    json.optBoolean("ok") && json.optBoolean("allowed")
  }.getOrDefault(false)

  internal fun permitted(context: Context, program: JSONObject): Boolean {
    if (!program.has("publisher")) return true
    val stored = program.optJSONObject("publisher") ?: return false
    val uid = stored.optInt("uid", -1)
    return uid >= 10000 && runCatching {
      stored.getString("identity") == capture(context, uid).getString("identity") && granted(context, uid, "taku.root")
    }.getOrDefault(false)
  }
}
