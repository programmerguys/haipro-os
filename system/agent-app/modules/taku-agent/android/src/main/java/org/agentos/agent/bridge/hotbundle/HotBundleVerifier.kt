package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.io.InputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONObject

/**
 * Native ABI of this APK as seen by a hot JS bundle. A bundle declares the lowest host ABI it needs
 * (`minAbi`); bump [HOST] whenever a native module, TurboModule signature or Fabric component that JS
 * calls changes incompatibly. A slot staged under another host ABI is never launched (see
 * [SlotRecord.hostAbi]), so an APK update silently retires hot bundles built for the old native side.
 */
object HotBundleAbi {
  const val HOST = 1
}

/** Why a hot bundle was refused. Codes are stable strings for logs, status JSON and the drill tooling. */
class HotBundleRejected(val code: String, detail: String) : Exception("$code: $detail")

/**
 * Signed hot-bundle manifest (`haipro.hot-bundle/1`), the same envelope shape as the system OTA
 * (`flavors/haipro/ota/README.md`): the signature covers the raw UTF-8 bytes of `payload`, which is never
 * re-serialised on either side.
 */
data class HotBundleManifest(
  val buildId: String,
  val rollbackIndex: Long,
  val minAbi: Int,
  val bundleFile: String,
  val sha256: String,
  val size: Long,
  val createdAt: Long,
  /** Owner-signed drill knob for on-device poison rehearsals; null in normal builds. */
  val drill: String?,
  val keyId: String,
) {
  companion object {
    const val ENVELOPE_SCHEMA = "haipro.hot-bundle-signed/1"
    const val PAYLOAD_SCHEMA = "haipro.hot-bundle/1"
    const val BUNDLE_FILE = "index.android.bundle"
    const val MAX_BUNDLE_BYTES = 64L * 1024 * 1024
    const val MAX_ENVELOPE_BYTES = 64 * 1024
    val DRILLS = setOf("withhold-commit", "crash-early")
    private val BUILD_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** Parses the payload fields after the signature has been checked; never trusts unsigned bytes. */
    internal fun fromPayload(payload: String, keyId: String): HotBundleManifest {
      val json = try { JSONObject(payload) } catch (e: Exception) { throw HotBundleRejected("MALFORMED", "payload is not JSON") }
      if (json.optString("schema") != PAYLOAD_SCHEMA) throw HotBundleRejected("MALFORMED", "payload schema")
      val buildId = json.optString("buildId")
      if (!BUILD_ID.matches(buildId)) throw HotBundleRejected("MALFORMED", "buildId")
      val rollbackIndex = json.optLong("rollbackIndex", -1)
      if (rollbackIndex < 0) throw HotBundleRejected("MALFORMED", "rollbackIndex")
      val minAbi = json.optInt("minAbi", -1)
      if (minAbi < 0) throw HotBundleRejected("MALFORMED", "minAbi")
      val bundle = json.optJSONObject("bundle") ?: throw HotBundleRejected("MALFORMED", "bundle")
      val file = bundle.optString("file")
      if (file != BUNDLE_FILE) throw HotBundleRejected("MALFORMED", "bundle.file must be $BUNDLE_FILE")
      val sha = bundle.optString("sha256")
      if (!SHA256.matches(sha)) throw HotBundleRejected("MALFORMED", "bundle.sha256")
      val size = bundle.optLong("size", -1)
      if (size <= 0 || size > MAX_BUNDLE_BYTES) throw HotBundleRejected("MALFORMED", "bundle.size")
      val drill = if (json.has("drill") && !json.isNull("drill")) json.optString("drill") else null
      if (drill != null && drill !in DRILLS) throw HotBundleRejected("MALFORMED", "drill")
      return HotBundleManifest(buildId, rollbackIndex, minAbi, file, sha, size, json.optLong("createdAt", 0), drill, keyId)
    }
  }
}

/**
 * Trusted Ed25519 public keys. Key ids follow the OTA rule: `ed25519:` + the first 16 hex chars of
 * SHA-256(SPKI DER), so a manifest cannot claim a key the phone does not hold. Trust only ever comes
 * from read-only locations (APK asset or a system partition, see HotBundleRuntime); never from the
 * app's writable files, which JS can reach through expo-file-system.
 */
class TrustAnchors(private val keys: Map<String, PublicKey>) {
  val size: Int get() = keys.size
  val ids: Set<String> get() = keys.keys
  operator fun get(keyId: String): PublicKey? = keys[keyId]

  companion object {
    val EMPTY = TrustAnchors(emptyMap())

    fun keyId(spkiDer: ByteArray): String = "ed25519:" + sha256Hex(spkiDer).substring(0, 16)

    fun fromSpki(vararg spkiDer: ByteArray): TrustAnchors =
      TrustAnchors(spkiDer.associate { keyId(it) to KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(it)) })

    /** `{"schema":"haipro.hot-bundle-trust/1","keys":[{"keyId":"ed25519:…","spki":"<base64 DER>"}]}`. */
    fun parse(text: String): TrustAnchors {
      val json = JSONObject(text)
      require(json.optString("schema") == "haipro.hot-bundle-trust/1") { "trust schema" }
      val list = json.getJSONArray("keys")
      val keys = LinkedHashMap<String, PublicKey>()
      for (i in 0 until list.length()) {
        val entry = list.getJSONObject(i)
        val der = Base64.getDecoder().decode(entry.getString("spki"))
        val id = keyId(der)
        require(entry.optString("keyId", id) == id) { "keyId does not match spki" }
        keys[id] = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der))
      }
      return TrustAnchors(keys)
    }

    fun merge(vararg anchors: TrustAnchors): TrustAnchors = TrustAnchors(anchors.flatMap { it.keys.entries }.associate { it.key to it.value })
  }
}

/** Ed25519 + SHA-256 + monotonic rollback_index + min_abi gates for incoming hot bundles. */
class HotBundleVerifier(private val trust: TrustAnchors, private val hostAbi: Int = HotBundleAbi.HOST) {
  val hasTrust: Boolean get() = trust.size > 0
  val trustedKeyIds: Set<String> get() = trust.ids

  /** Checks the envelope's signature and payload shape; the bundle bytes are checked separately. */
  fun verifyEnvelope(envelopeBytes: ByteArray): HotBundleManifest {
    if (!hasTrust) throw HotBundleRejected("NO_TRUST", "no trusted hot-bundle key installed")
    if (envelopeBytes.size > HotBundleManifest.MAX_ENVELOPE_BYTES) throw HotBundleRejected("MALFORMED", "envelope too large")
    val envelope = try { JSONObject(String(envelopeBytes, Charsets.UTF_8)) } catch (e: Exception) { throw HotBundleRejected("MALFORMED", "envelope is not JSON") }
    if (envelope.optString("schema") != HotBundleManifest.ENVELOPE_SCHEMA) throw HotBundleRejected("MALFORMED", "envelope schema")
    val payload = envelope.opt("payload") as? String ?: throw HotBundleRejected("MALFORMED", "payload must be a string")
    val signature = envelope.optJSONObject("signature") ?: throw HotBundleRejected("MALFORMED", "signature")
    if (signature.optString("alg") != "ed25519") throw HotBundleRejected("UNSUPPORTED_ALG", signature.optString("alg"))
    val keyId = signature.optString("keyId")
    val key = trust[keyId] ?: throw HotBundleRejected("UNTRUSTED_KEY", keyId)
    val value = try { Base64.getDecoder().decode(signature.optString("value")) } catch (e: IllegalArgumentException) { throw HotBundleRejected("BAD_SIGNATURE", "not base64") }
    if (value.size != 64) throw HotBundleRejected("BAD_SIGNATURE", "length ${value.size}")
    val ok = try {
      Signature.getInstance("Ed25519").run {
        initVerify(key)
        update(payload.toByteArray(Charsets.UTF_8))
        verify(value)
      }
    } catch (e: Exception) { false }
    if (!ok) throw HotBundleRejected("BAD_SIGNATURE", "signature does not verify")
    val manifest = HotBundleManifest.fromPayload(payload, keyId)
    if (manifest.minAbi > hostAbi) throw HotBundleRejected("ABI_TOO_NEW", "bundle needs host ABI ${manifest.minAbi}, host is $hostAbi")
    return manifest
  }

  /** Anti-downgrade + quarantine gates applied when a bundle is offered for staging. */
  fun checkAdmission(manifest: HotBundleManifest, rollbackFloor: Long, quarantined: Set<String>) {
    if (manifest.rollbackIndex < rollbackFloor) throw HotBundleRejected("ROLLBACK", "rollbackIndex ${manifest.rollbackIndex} < floor $rollbackFloor")
    if (manifest.buildId in quarantined) throw HotBundleRejected("QUARANTINED", manifest.buildId)
  }

  fun checkBundle(manifest: HotBundleManifest, bundle: File) {
    if (!bundle.isFile) throw HotBundleRejected("MISSING_BUNDLE", bundle.name)
    if (bundle.length() != manifest.size) throw HotBundleRejected("SIZE_MISMATCH", "${bundle.length()} != ${manifest.size}")
    val actual = bundle.inputStream().use { sha256Hex(it) }
    if (actual != manifest.sha256) throw HotBundleRejected("SHA_MISMATCH", "bundle digest differs from the signed manifest")
  }
}

internal fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun sha256Hex(input: InputStream): String {
  val digest = MessageDigest.getInstance("SHA-256")
  val buffer = ByteArray(64 * 1024)
  while (true) {
    val n = input.read(buffer)
    if (n < 0) break
    digest.update(buffer, 0, n)
  }
  return hex(digest.digest())
}

internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
