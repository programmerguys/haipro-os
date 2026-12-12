// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.hotbundle

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import java.io.File
import java.util.Base64
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import org.json.JSONObject
import org.json.JSONTokener

/** A signed APK may delegate exactly one signer to the platform's fixed, certificate-pinned
 * Assistant. The delegation is read from the installed APK again, not from a resource overlay,
 * a preference, an inbox, a caller argument, or a previous provider result. */
internal object DeviceSignerTrust {
  private const val AUTHORITY = "org.agentos.assistant.agent-gateway"
  private const val PACKAGE = "org.agentos.assistant"
  private const val PERMISSION = "org.agentos.permission.AGENT_CLIENT"
  private const val SCHEMA = "haipro.hot-bundle-trust/1"
  private const val TIMEOUT_MS = 650L
  private val hash = Regex("[a-f0-9]{64}")
  private val factory = Regex("factory-[a-f0-9]{48}")
  private val ed25519Der = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

  internal data class Gateway(
    val owner: Boolean, val authority: String, val packageName: String, val uid: Int,
    val platformSigned: Boolean, val sameSigner: Boolean, val certificate: String,
  )

  fun fromInstalledApk(context: Context): TrustAnchors? = bounded(TIMEOUT_MS) {
    resolve(File(context.applicationInfo.sourceDir), { identity(context) }) {
      context.contentResolver.call(Uri.parse("content://$AUTHORITY"), "liveosDeviceTrust", "{}", null)
        ?.getString("result")
    }
  }

  /** Never do provider or package-manager IPC on the application main thread or the inbox worker.
   * No callback may mutate the manager after timeout. At most two attempts before loading on opted-in builds. */
  internal fun bounded(timeoutMs: Long, load: () -> TrustAnchors?): TrustAnchors? {
    val work = FutureTask { load() }
    Thread(work, "liveos-device-trust").apply { isDaemon = true; start() }
    return try {
      work.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      null
    } catch (_: Exception) {
      null
    } finally {
      work.cancel(true)
    }
  }

  @Suppress("DEPRECATION")
  private fun identity(context: Context): Gateway? {
    val users = context.getSystemService(UserManager::class.java) ?: return null
    val owner = Process.myUserHandle() == UserHandle.getUserHandleForUid(0) &&
      users.isUserUnlocked && users.isUserForeground
    if (!owner) return null
    val pm = context.packageManager
    val info = pm.resolveContentProvider(AUTHORITY, 0) ?: return null
    if (!info.enabled || !info.exported || info.readPermission != PERMISSION || info.writePermission != PERMISSION) return null
    val cert = pm.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
      .signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
    return Gateway(owner, info.authority, info.packageName, info.applicationInfo.uid,
      pm.checkSignatures("android", PACKAGE) == PackageManager.SIGNATURE_MATCH,
      pm.checkSignatures(context.packageName, PACKAGE) == PackageManager.SIGNATURE_MATCH,
      sha256Hex(cert.toByteArray()))
  }

  internal fun resolve(apk: File, identity: () -> Gateway?, read: () -> String?): TrustAnchors? {
    val (build, pin) = ZipFile(apk).use { zip ->
      val anchors = zip.json("assets/hot-bundle/trust.json")
      if (anchors.opt("schema") != SCHEMA || anchors.getJSONArray("keys").length() != 0) return null
      val delegation = anchors.optJSONObject("deviceSigner") ?: return null
      val pin = delegation.opt("certificateSha256") as? String ?: return null
      val build = delegation.opt("baseBuildId") as? String ?: return null
      if (!hash.matches(pin) || !factory.matches(build) || delegation.opt("authority") != AUTHORITY) return null
      val base = zip.json("assets/liveos-base/base.json")
      if (base.opt("schema") != "haipro.liveos-base/1" || base.opt("baseBuildId") != build ||
        base.opt("hostAbi") != HotBundleAbi.HOST) return null
      build to pin
    }
    val peer = identity() ?: return null
    if (!peer.owner || peer.authority != AUTHORITY || peer.packageName != PACKAGE ||
      peer.uid != Process.SYSTEM_UID || !peer.platformSigned || !peer.sameSigner || peer.certificate != pin) return null
    if (Thread.currentThread().isInterrupted) return null
    val raw = read() ?: return null
    if (raw.length > 4096 || identity() != peer) return null
    val answer = parseDocument(raw)
    if (answer.opt("ok") != true || answer.has("resultUri")) return null
    val result = answer.getJSONObject("result")
    if (result.opt("baseBuildId") != build) return null
    val trust = result.getJSONObject("trust")
    if (trust.opt("schema") != SCHEMA) return null
    val keys = trust.getJSONArray("keys")
    if (keys.length() != 1) return null
    val key = keys.getJSONObject(0)
    val encoded = key.opt("spki") as? String ?: return null
    val der = Base64.getDecoder().decode(encoded)
    if (der.size != 44 || Base64.getEncoder().encodeToString(der) != encoded ||
      !der.copyOfRange(0, ed25519Der.size).contentEquals(ed25519Der) ||
      key.opt("keyId") != TrustAnchors.keyId(der)) return null
    return TrustAnchors.fromSpki(der)
  }

  private fun ZipFile.json(name: String): JSONObject {
    val entry = requireNotNull(getEntry(name))
    require(entry.size in 1..8192L)
    val bytes = getInputStream(entry).use { it.readNBytes(8193) }
    require(bytes.size.toLong() == entry.size)
    return parseDocument(String(bytes, Charsets.UTF_8))
  }

  private fun parseDocument(raw: String): JSONObject {
    require(!raw.contains('\u0000'))
    val tokens = JSONTokener(raw)
    return JSONObject(tokens).also { require(tokens.nextClean() == '\u0000') }
  }
}
