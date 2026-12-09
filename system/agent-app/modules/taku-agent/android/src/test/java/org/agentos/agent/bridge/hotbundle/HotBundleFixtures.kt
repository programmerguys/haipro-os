package org.agentos.agent.bridge.hotbundle

import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.PriorityQueue
import org.json.JSONObject

/** Test-only signer: a fresh Ed25519 key per test run, never written anywhere. */
class TestSigner(val pair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()) {
  val spki: ByteArray get() = pair.public.encoded
  val keyId: String get() = TrustAnchors.keyId(spki)
  val trust: TrustAnchors get() = TrustAnchors.fromSpki(spki)

  fun payload(
    buildId: String,
    bundle: ByteArray,
    rollbackIndex: Long = 1,
    minAbi: Int = 1,
    drill: String? = null,
    sha: String = sha256Hex(bundle),
    size: Long = bundle.size.toLong(),
  ): String = JSONObject()
    .put("schema", HotBundleManifest.PAYLOAD_SCHEMA).put("buildId", buildId).put("rollbackIndex", rollbackIndex)
    .put("minAbi", minAbi).put("createdAt", 1_800_000_000L)
    .put("bundle", JSONObject().put("file", HotBundleManifest.BUNDLE_FILE).put("sha256", sha).put("size", size))
    .apply { if (drill != null) put("drill", drill) }
    .toString()

  fun sign(payload: String, keyId: String = this.keyId, alg: String = "ed25519"): ByteArray {
    val sig = Signature.getInstance("Ed25519").run {
      initSign(pair.private)
      update(payload.toByteArray(Charsets.UTF_8))
      sign()
    }
    return JSONObject()
      .put("schema", HotBundleManifest.ENVELOPE_SCHEMA).put("payload", payload)
      .put("signature", JSONObject().put("alg", alg).put("keyId", keyId).put("value", Base64.getEncoder().encodeToString(sig)))
      .toString().toByteArray(Charsets.UTF_8)
  }

  fun envelope(buildId: String, bundle: ByteArray, rollbackIndex: Long = 1, minAbi: Int = 1, drill: String? = null): ByteArray =
    sign(payload(buildId, bundle, rollbackIndex, minAbi, drill))
}

/** Virtual time shared by the manager's clock and the watchdog's scheduler. */
class ManualScheduler : HotBundleScheduler {
  var now = 1_000_000L
  private var seq = 0L
  private data class Job(val at: Long, val seq: Long, val task: Runnable, var cancelled: Boolean = false)
  private val jobs = PriorityQueue<Job>(compareBy<Job>({ it.at }, { it.seq }))

  override fun schedule(delayMs: Long, task: Runnable): Cancellable {
    val job = Job(now + delayMs, seq++, task)
    synchronized(jobs) { jobs += job }
    return Cancellable { job.cancelled = true }
  }

  fun advance(ms: Long) {
    val until = now + ms
    while (true) {
      val job = synchronized(jobs) { jobs.peek()?.takeIf { it.at <= until }?.also { jobs.poll() } } ?: break
      now = job.at
      if (!job.cancelled) job.task.run()
    }
    now = until
  }

  val pending: Int get() = synchronized(jobs) { jobs.count { !it.cancelled } }
}

/** Fake fs-verity: "seals" by remembering a digest; [tamperDigest] simulates the kernel reporting otherwise. */
class FakeVerity : FsVerity {
  val sealed = HashMap<String, String>()
  var enableWorks = true
  override fun enable(file: File): String? = if (!enableWorks) null else ("verity-" + sha256Hex(file.readBytes())).also { sealed[file.absolutePath] = it }
  override fun digest(file: File): String? = sealed[file.absolutePath]
}

fun bundleBytes(tag: String, size: Int = 4096): ByteArray {
  val seed = "/* hot bundle $tag */\n".toByteArray()
  return ByteArray(size) { i -> if (i < seed.size) seed[i] else ((i * 31 + tag.hashCode()) and 0x7f).toByte() }
}

fun ByteArray.stream() = ByteArrayInputStream(this)

/** A split (manifest v2) payload; [patches] are raw JSON patch entries. */
fun TestSigner.splitPayload(
  buildId: String,
  vendor: ByteArray,
  app: ByteArray,
  rollbackIndex: Long = 1,
  patches: List<JSONObject> = emptyList(),
  appSha: String = sha256Hex(app),
  layerOrder: List<String> = HotBundleManifest.SPLIT_FILES,
): String {
  val bytes = mapOf(HotBundleManifest.VENDOR_FILE to vendor, HotBundleManifest.APP_FILE to app)
  val layers = org.json.JSONArray()
  for (name in layerOrder) {
    val data = bytes.getValue(name)
    layers.put(JSONObject().put("file", name).put("sha256", if (name == HotBundleManifest.APP_FILE) appSha else sha256Hex(data)).put("size", data.size))
  }
  return JSONObject()
    .put("schema", HotBundleManifest.PAYLOAD_SCHEMA_V2).put("buildId", buildId).put("rollbackIndex", rollbackIndex)
    .put("minAbi", 1).put("createdAt", 1_800_000_000L).put("layout", HotBundleManifest.LAYOUT_SPLIT).put("layers", layers)
    .apply { if (patches.isNotEmpty()) put("patches", org.json.JSONArray(patches)) }
    .toString()
}

fun hpdPatchEntry(file: String, baseBuildId: String, base: ByteArray, patch: ByteArray): JSONObject = JSONObject()
  .put("file", file).put("codec", "hpd1").put("baseBuildId", baseBuildId).put("baseSha256", sha256Hex(base))
  .put("patchFile", file + HotBundleManifest.PATCH_SUFFIX).put("patchSha256", sha256Hex(patch)).put("patchSize", patch.size)

fun reuseEntry(file: String, baseBuildId: String, base: ByteArray): JSONObject = JSONObject()
  .put("file", file).put("codec", "reuse").put("baseBuildId", baseBuildId).put("baseSha256", sha256Hex(base))

/**
 * Minimal HPD1 encoder for tests (the real differ is flavors/haipro/ota/hpdiff.py): explicit control
 * triples (add, extra, seek) over [old]/[new]; streams are zlib-deflated like the Python side.
 */
object TestHpd {
  data class Triple3(val add: Long, val extra: Long, val seek: Long)

  fun encode(
    old: ByteArray, new: ByteArray, triples: List<Triple3>,
    diffOverride: ByteArray? = null, newShaOverride: ByteArray? = null, newSizeOverride: Long? = null,
  ): ByteArray {
    val ctrl = java.io.ByteArrayOutputStream()
    val diff = java.io.ByteArrayOutputStream()
    val extra = java.io.ByteArrayOutputStream()
    var np = 0; var op = 0L
    for (t in triples) {
      varint(t.add, ctrl); varint(t.extra, ctrl); varint(if (t.seek >= 0) t.seek shl 1 else ((-t.seek) shl 1) - 1, ctrl)
      if (diffOverride == null) for (i in 0 until t.add.toInt()) diff.write((new[np + i] - old[(op + i).toInt()]) and 0xff)
      np += t.add.toInt(); op += t.add
      if (np + t.extra <= new.size) extra.write(new, np, t.extra.toInt())
      np += t.extra.toInt()
      op += t.seek
    }
    val streams = listOf(ctrl.toByteArray(), diffOverride ?: diff.toByteArray(), extra.toByteArray()).map(::deflate)
    val header = java.nio.ByteBuffer.allocate(HotBundleDelta.HEADER_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN)
      .put("HPD1".toByteArray()).putLong(old.size.toLong()).putLong(newSizeOverride ?: new.size.toLong())
      .put(java.security.MessageDigest.getInstance("SHA-256").digest(old))
      .put(newShaOverride ?: java.security.MessageDigest.getInstance("SHA-256").digest(new))
      .putInt(streams[0].size).putInt(streams[1].size).putInt(streams[2].size)
    return header.array() + streams[0] + streams[1] + streams[2]
  }

  /** Copy-with-add over the common prefix, the rest as extra bytes. */
  fun simple(old: ByteArray, new: ByteArray): ByteArray {
    val add = minOf(old.size, new.size).toLong()
    return encode(old, new, listOf(Triple3(add, new.size - add, 0)))
  }

  fun deflate(bytes: ByteArray): ByteArray {
    val d = java.util.zip.Deflater(9)
    d.setInput(bytes); d.finish()
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(4096)
    while (!d.finished()) out.write(buf, 0, d.deflate(buf))
    d.end()
    return out.toByteArray()
  }

  private fun varint(value: Long, out: java.io.ByteArrayOutputStream) {
    var v = value
    while (true) {
      val b = (v and 0x7f).toInt(); v = v ushr 7
      if (v != 0L) out.write(b or 0x80) else { out.write(b); return }
    }
  }
}

/** Reads a test resource directory (src/test/resources/hotbundle/<name>). */
fun resourceDir(name: String): File = File(requireNotNull(TestSigner::class.java.classLoader!!.getResource("hotbundle/$name")) { name }.toURI())
