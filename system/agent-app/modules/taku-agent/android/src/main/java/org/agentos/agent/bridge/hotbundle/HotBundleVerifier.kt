package org.agentos.agent.bridge.hotbundle

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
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

/** One file of a slot as the signed manifest names it. */
data class LayerFile(val name: String, val sha256: String, val size: Long)

/**
 * How a layer can be delivered without its full bytes (manifest v2): `hpd1` = an HPD1 delta against the
 * file with [baseSha256] from build [baseBuildId] (a slot on the phone); `reuse` = that base file is the
 * layer, byte for byte (an unchanged vendor layer). The patch file's own digest is signed, so a damaged
 * download is refused before any byte of it is interpreted.
 */
data class LayerPatch(
  val file: String,
  val codec: String,
  val patchFile: String?,
  val patchSha256: String?,
  val patchSize: Long,
  val baseBuildId: String,
  val baseSha256: String,
)

/**
 * Signed hot-bundle manifest, the same envelope shape as the system OTA (`flavors/haipro/ota/README.md`):
 * the signature covers the raw UTF-8 bytes of `payload`, which is never re-serialised on either side.
 *
 * - `haipro.hot-bundle/1` (M1.1): one `index.android.bundle`.
 * - `haipro.hot-bundle/2` (M1.3): layout `split-hbc`, two Hermes bytecode layers loaded in order into one
 *   runtime, `vendor.hbc` (node_modules, immutable between most releases) then `app.hbc`, each with its
 *   own SHA-256/size, plus optional per-layer [LayerPatch]es. [sha256]/[size] are then the content id
 *   (SHA-256 over `name:sha256:size` lines) and the total size, so slot records keep one identity.
 * - `haipro.hot-bundle/3` (W2 overlay): layout `split-hbc-overlay`, three layers in load order
 *   `vendor.hbc` → `overlay.hbc` → `app.hbc`. Vendor and app are the [baseBuildId] build's layers byte for
 *   byte (only `reuse` patches, all naming [baseBuildId]); the overlay holds the changed first-party module
 *   definitions and always travels whole. Metro's production `define` keeps the first definition of an id,
 *   so loading the overlay before the app layer replaces exactly those modules.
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
  val layout: String = LAYOUT_SINGLE,
  val files: List<LayerFile> = listOf(LayerFile(bundleFile, sha256, size)),
  val patches: List<LayerPatch> = emptyList(),
  /** v3 only: the full split build whose vendor/app layers this overlay build reuses. */
  val baseBuildId: String? = null,
) {
  /** Loaded layer by layer through [HotBundleSplitLoader] (v2 split and v3 overlay builds). */
  val split: Boolean get() = layout == LAYOUT_SPLIT || layout == LAYOUT_OVERLAY
  val overlay: Boolean get() = layout == LAYOUT_OVERLAY
  /** The full split build this build's vendor/app layers belong to: itself (v2) or its base (v3). */
  val lineage: String get() = baseBuildId ?: buildId

  companion object {
    const val ENVELOPE_SCHEMA = "haipro.hot-bundle-signed/1"
    const val PAYLOAD_SCHEMA = "haipro.hot-bundle/1"
    const val PAYLOAD_SCHEMA_V2 = "haipro.hot-bundle/2"
    const val PAYLOAD_SCHEMA_V3 = "haipro.hot-bundle/3"
    const val BUNDLE_FILE = "index.android.bundle"
    const val LAYOUT_SINGLE = "single"
    const val LAYOUT_SPLIT = "split-hbc"
    const val LAYOUT_OVERLAY = "split-hbc-overlay"
    const val VENDOR_FILE = "vendor.hbc"
    const val OVERLAY_FILE = "overlay.hbc"
    const val APP_FILE = "app.hbc"
    /** Load order of a split slot: the vendor layer creates the module registry the app layer fills. */
    val SPLIT_FILES = listOf(VENDOR_FILE, APP_FILE)
    /** Load order of an overlay slot: the overlay's definitions must land before the app layer's. */
    val OVERLAY_FILES = listOf(VENDOR_FILE, OVERLAY_FILE, APP_FILE)
    const val PATCH_SUFFIX = ".hpd1"
    val CODECS = setOf("hpd1", "reuse")
    const val MAX_BUNDLE_BYTES = 64L * 1024 * 1024
    const val MAX_ENVELOPE_BYTES = 64 * 1024
    val DRILLS = setOf("withhold-commit", "crash-early")
    private val BUILD_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val SHA256 = Regex("[0-9a-f]{64}")

    /**
     * [key] as a JSON integer within [min]..[max], or null. Only integral JSON numbers count: a float
     * (`1.5`, `1e0`), a string or a boolean is refused instead of being coerced the way `optInt` /
     * `optLong` do, and an out-of-range value is never truncated into range.
     */
    internal fun strictLong(json: JSONObject, key: String, min: Long, max: Long): Long? {
      val value: Long = when (val raw = json.opt(key)) {
        is Int -> raw.toLong()
        is Long -> raw
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        is BigInteger -> if (raw.bitLength() < 64) raw.toLong() else return null
        else -> return null
      }
      return value.takeIf { it in min..max }
    }

    /** Content id of a split slot: binds every layer's name, digest and size into one digest. */
    fun contentId(files: List<LayerFile>): String =
      sha256Hex(files.joinToString("") { "${it.name}:${it.sha256}:${it.size}\n" }.toByteArray(Charsets.UTF_8))

    /** Parses the payload fields after the signature has been checked; never trusts unsigned bytes. */
    internal fun fromPayload(payload: String, keyId: String): HotBundleManifest {
      val json = try { JSONObject(payload) } catch (e: Exception) { throw HotBundleRejected("MALFORMED", "payload is not JSON") }
      val schema = json.optString("schema")
      if (schema != PAYLOAD_SCHEMA && schema != PAYLOAD_SCHEMA_V2 && schema != PAYLOAD_SCHEMA_V3) throw HotBundleRejected("MALFORMED", "payload schema")
      val buildId = json.optString("buildId")
      if (!BUILD_ID.matches(buildId)) throw HotBundleRejected("MALFORMED", "buildId")
      val rollbackIndex = strictLong(json, "rollbackIndex", 0, Long.MAX_VALUE) ?: throw HotBundleRejected("MALFORMED", "rollbackIndex")
      // Strict: `optInt` would truncate 1.9 to 1 and wrap 4294967297 to 1, letting a bundle that needs a
      // newer native side pass the ABI gate on an older host.
      val minAbi = strictLong(json, "minAbi", 0, Int.MAX_VALUE.toLong())?.toInt() ?: throw HotBundleRejected("MALFORMED", "minAbi")
      val drill = if (json.has("drill") && !json.isNull("drill")) json.optString("drill") else null
      if (drill != null && drill !in DRILLS) throw HotBundleRejected("MALFORMED", "drill")
      val createdAt = json.optLong("createdAt", 0)
      if (schema == PAYLOAD_SCHEMA_V2) return fromSplitPayload(json, buildId, rollbackIndex, minAbi, createdAt, drill, keyId, overlay = false)
      if (schema == PAYLOAD_SCHEMA_V3) return fromSplitPayload(json, buildId, rollbackIndex, minAbi, createdAt, drill, keyId, overlay = true)
      val bundle = json.optJSONObject("bundle") ?: throw HotBundleRejected("MALFORMED", "bundle")
      val file = bundle.optString("file")
      if (file != BUNDLE_FILE) throw HotBundleRejected("MALFORMED", "bundle.file must be $BUNDLE_FILE")
      val sha = bundle.optString("sha256")
      if (!SHA256.matches(sha)) throw HotBundleRejected("MALFORMED", "bundle.sha256")
      val size = strictLong(bundle, "size", 1, MAX_BUNDLE_BYTES) ?: -1
      if (size <= 0 || size > MAX_BUNDLE_BYTES) throw HotBundleRejected("MALFORMED", "bundle.size")
      return HotBundleManifest(buildId, rollbackIndex, minAbi, file, sha, size, createdAt, drill, keyId)
    }

    private fun fromSplitPayload(
      json: JSONObject, buildId: String, rollbackIndex: Long, minAbi: Int, createdAt: Long, drill: String?, keyId: String, overlay: Boolean,
    ): HotBundleManifest {
      val layout = if (overlay) LAYOUT_OVERLAY else LAYOUT_SPLIT
      val order = if (overlay) OVERLAY_FILES else SPLIT_FILES
      if (json.optString("layout") != layout) throw HotBundleRejected("MALFORMED", "layout")
      val baseBuildId = if (overlay) {
        val base = json.optString("baseBuildId")
        if (!BUILD_ID.matches(base)) throw HotBundleRejected("MALFORMED", "baseBuildId")
        if (base == buildId) throw HotBundleRejected("MALFORMED", "an overlay build cannot be its own base")
        base
      } else null
      val layers = json.optJSONArray("layers") ?: throw HotBundleRejected("MALFORMED", "layers")
      if (layers.length() != order.size) throw HotBundleRejected("MALFORMED", "layers must be ${order.joinToString()}")
      val files = (0 until layers.length()).map { i ->
        val layer = layers.optJSONObject(i) ?: throw HotBundleRejected("MALFORMED", "layers[$i]")
        val name = layer.optString("file")
        if (name != order[i]) throw HotBundleRejected("MALFORMED", "layers[$i].file must be ${order[i]}")
        val sha = layer.optString("sha256")
        if (!SHA256.matches(sha)) throw HotBundleRejected("MALFORMED", "layers[$i].sha256")
        val size = strictLong(layer, "size", 1, MAX_BUNDLE_BYTES) ?: -1
        if (size <= 0 || size > MAX_BUNDLE_BYTES) throw HotBundleRejected("MALFORMED", "layers[$i].size")
        LayerFile(name, sha, size)
      }
      val total = files.sumOf { it.size }
      if (total > MAX_BUNDLE_BYTES) throw HotBundleRejected("MALFORMED", "total size")
      val patchJson = json.optJSONArray("patches")
      val patches = (0 until (patchJson?.length() ?: 0)).map { i ->
        val p = patchJson!!.optJSONObject(i) ?: throw HotBundleRejected("MALFORMED", "patches[$i]")
        val file = p.optString("file")
        if (file !in SPLIT_FILES) throw HotBundleRejected("MALFORMED", "patches[$i].file")
        val codec = p.optString("codec")
        if (codec !in CODECS) throw HotBundleRejected("MALFORMED", "patches[$i].codec")
        val baseBuild = p.optString("baseBuildId")
        if (!BUILD_ID.matches(baseBuild)) throw HotBundleRejected("MALFORMED", "patches[$i].baseBuildId")
        // v3: vendor and app are the base's files as they are; the overlay always ships whole.
        if (overlay && codec != "reuse") throw HotBundleRejected("MALFORMED", "patches[$i]: overlay builds only reuse base layers")
        if (overlay && baseBuild != baseBuildId) throw HotBundleRejected("MALFORMED", "patches[$i].baseBuildId is not the build's baseBuildId")
        val baseSha = p.optString("baseSha256")
        if (!SHA256.matches(baseSha)) throw HotBundleRejected("MALFORMED", "patches[$i].baseSha256")
        if (codec == "reuse") {
          if (baseSha != files.first { it.name == file }.sha256) throw HotBundleRejected("MALFORMED", "patches[$i] reuse of a different file")
          LayerPatch(file, codec, null, null, 0, baseBuild, baseSha)
        } else {
          val patchFile = p.optString("patchFile")
          if (patchFile != file + PATCH_SUFFIX) throw HotBundleRejected("MALFORMED", "patches[$i].patchFile")
          val patchSha = p.optString("patchSha256")
          if (!SHA256.matches(patchSha)) throw HotBundleRejected("MALFORMED", "patches[$i].patchSha256")
          val patchSize = strictLong(p, "patchSize", 0, MAX_BUNDLE_BYTES) ?: -1
          if (patchSize <= HotBundleDelta.HEADER_SIZE || patchSize > MAX_BUNDLE_BYTES) throw HotBundleRejected("MALFORMED", "patches[$i].patchSize")
          LayerPatch(file, codec, patchFile, patchSha, patchSize, baseBuild, baseSha)
        }
      }
      if (patches.map { it.file }.toSet().size != patches.size) throw HotBundleRejected("MALFORMED", "duplicate patch")
      return HotBundleManifest(
        buildId, rollbackIndex, minAbi, APP_FILE, contentId(files), total, createdAt, drill, keyId,
        layout = layout, files = files, patches = patches, baseBuildId = baseBuildId,
      )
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
    check(!manifest.split) { "split manifests are checked per layer (checkFile)" }
    checkFile(manifest.files.single(), bundle)
  }

  /** Size + SHA-256 of one slot file against its signed entry. */
  fun checkFile(spec: LayerFile, file: File) {
    BoundedFiles.rejectSymlink(file)
    if (!file.isFile) throw HotBundleRejected("MISSING_BUNDLE", file.name)
    if (file.length() != spec.size) throw HotBundleRejected("SIZE_MISMATCH", "${spec.name}: ${file.length()} != ${spec.size}")
    val actual = file.inputStream().use { sha256Hex(it) }
    if (actual != spec.sha256) throw HotBundleRejected("SHA_MISMATCH", "${spec.name} digest differs from the signed manifest")
  }
}

/**
 * Reads of untrusted on-disk control files (slot and inbox `manifest.json`). The size gate comes before
 * any buffering and the read itself is bounded, so a huge or growing file can never allocate more than
 * [HotBundleManifest.MAX_ENVELOPE_BYTES] + 1 bytes (an OutOfMemoryError is not an Exception and would
 * otherwise escape every `catch (e: Exception)` on the launch path). Symbolic links are refused, for the
 * file and for the directory holding it: slot and inbox content must be what was written there.
 */
internal object BoundedFiles {
  fun rejectSymlink(file: File) {
    if (Files.isSymbolicLink(file.toPath())) throw HotBundleRejected("SYMLINK", "${file.name} is a symbolic link")
  }

  fun readManifest(file: File, max: Int = HotBundleManifest.MAX_ENVELOPE_BYTES): ByteArray {
    file.parentFile?.let(::rejectSymlink)
    val path = file.toPath()
    val attrs = try {
      Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
      throw HotBundleRejected("MISSING_MANIFEST", file.name)
    }
    if (attrs.isSymbolicLink) throw HotBundleRejected("SYMLINK", "${file.name} is a symbolic link")
    if (!attrs.isRegularFile) throw HotBundleRejected("MALFORMED", "${file.name} is not a regular file")
    if (attrs.size() > max) throw HotBundleRejected("MALFORMED", "envelope too large (${attrs.size()} bytes)")
    // NOFOLLOW at open time as well (O_NOFOLLOW): the link check above and the open are not atomic.
    Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
      val out = ByteArrayOutputStream(minOf(attrs.size().toInt(), max) + 1)
      val buffer = ByteArray(8 * 1024)
      while (true) {
        val n = input.read(buffer, 0, minOf(buffer.size, max + 1 - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
        if (out.size() > max) throw HotBundleRejected("MALFORMED", "envelope too large")
      }
      return out.toByteArray()
    }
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
