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
