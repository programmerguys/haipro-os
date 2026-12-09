package org.agentos.agent.bridge.genui

import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.agentos.agent.bridge.hotbundle.TrustAnchors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenUiDirectIngressTest {
  private val card = mapOf(
    "card" to Trees.node(GenUiType.Column, mapOf("gap" to 8L), "title", "temp"),
    "title" to Trees.node(GenUiType.Text, mapOf("text" to "天气")),
    "temp" to Trees.node(GenUiType.Metric, mapOf("label" to "温度", "value" to 21L, "unit" to "°C")),
  )
  private val pair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
  private val trust = TrustAnchors.fromSpki(pair.public.encoded)

  private fun signer(keys: KeyPair = pair) = GenUiAstCodec.Signer { bytes ->
    MessageDigest.getInstance("SHA-256").digest(keys.public.encoded).copyOf(8) to
      Signature.getInstance("Ed25519").run { initSign(keys.private); update(bytes); sign() }
  }

  private fun snapshot(sha: Boolean = false, sign: GenUiAstCodec.Signer? = signer()) =
    GenUiAstCodec.encode(Trees.snapshot("card", card), sha256 = sha, signer = sign)

  private fun temp(revision: Long, value: Long, sha: Boolean = false, sign: GenUiAstCodec.Signer? = signer()) =
    GenUiAstCodec.encode(GenUiFrame(revision, revision + 1, listOf(GenUiOp.PatchProps("temp", mapOf("value" to value), emptyList()))), sha256 = sha, signer = sign)

  private fun js(frame: ByteArray) = JSONObject(GenUiSurfaces.commitBytes(surface, frame))
  private fun jsBase64(frame: ByteArray) = JSONObject(GenUiSurfaces.commit(surface, Base64.getEncoder().encodeToString(frame)))

  private val surface = "test/direct/" + System.nanoTime()

  @Test fun `a signed native frame lands in the store and reaches listeners on the producer thread, no JS involved`() {
    val seen = ArrayList<Pair<Long, String>>()
    GenUiSurfaces.store(surface).addListener(object : GenUiAstStore.Listener {
      override fun onCommit(generation: Long, snapshot: GenUiSnapshot, diff: PatchDiff) { seen += generation to Thread.currentThread().name }
      override fun onReset(generation: Long) = Unit
    })
    val producer = Executors.newSingleThreadExecutor { Thread(it, "broker-push") }
    try {
      val first = producer.submit<GenUiDirectResult> { GenUiSurfaces.commitDirectBytes(surface, snapshot(), trust) }.get(5, TimeUnit.SECONDS)
      assertTrue(first.code, first.ok)
      val second = producer.submit<GenUiDirectResult> { GenUiSurfaces.commitDirectBytes(surface, temp(1, 22), trust) }.get(5, TimeUnit.SECONDS)
      assertTrue(second.code, second.ok)
      assertEquals(1, second.commit!!.diff.changeCount)
    } finally {
      producer.shutdownNow()
    }
    assertEquals(listOf(1L to "broker-push", 2L to "broker-push"), seen)
    assertEquals(22L, GenUiSurfaces.peek(surface)!!.snapshot.nodes["temp"]!!.props["value"])
    assertEquals(GenUiOrigin.DIRECT, GenUiSurfaces.owner(surface))
    assertEquals("direct", JSONObject(GenUiSurfaces.stats(surface)).getString("origin"))
    GenUiSurfaces.reset(surface)
  }

  @Test fun `the direct lane never accepts a frame on integrity alone`() {
    val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val signed = snapshot()
    val tampered = signed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
    val cases = listOf(
      "NO_TRUST_ANCHORS" to GenUiSurfaces.commitDirectBytes(surface, signed, TrustAnchors.EMPTY),
      "NO_TRUST_ANCHORS" to GenUiSurfaces.commitDirectBytes(surface, snapshot(sha = true, sign = null), TrustAnchors.EMPTY),
      "SIGNATURE_REQUIRED" to GenUiSurfaces.commitDirectBytes(surface, snapshot(sha = true, sign = null), trust),
      "UNTRUSTED_KEY" to GenUiSurfaces.commitDirectBytes(surface, snapshot(sign = signer(other)), trust),
      "BAD_SIGNATURE" to GenUiSurfaces.commitDirectBytes(surface, tampered, trust),
      "TOO_LARGE" to GenUiSurfaces.commitDirectBytes(surface, ByteArray(GenUiLimits.MAX_FRAME_BYTES + 1), trust),
      "BAD_SURFACE" to GenUiSurfaces.commitDirectBytes("bad surface id", signed, trust),
    )
    for ((code, result) in cases) {
      assertFalse(code, result.ok)
      assertEquals(code, result.code)
      assertEquals(0L, result.revision)
    }
    assertNull("refused frames claim nothing", GenUiSurfaces.owner(surface))
    assertEquals(0L, GenUiSurfaces.peek(surface)!!.snapshot.revision)
    val rejected = JSONObject(GenUiSurfaces.stats(surface)).getJSONObject("rejected")
    assertEquals(2, rejected.getInt("NO_TRUST_ANCHORS"))
    assertEquals(1, rejected.getInt("BAD_SIGNATURE"))
    GenUiSurfaces.reset(surface)
  }

  @Test fun `one writer lane per surface - first successful commit claims it, reset releases it`() {
    assertTrue(GenUiSurfaces.commitDirectBytes(surface, snapshot(), trust).ok)
    assertEquals("WRONG_ORIGIN", js(temp(1, 30, sign = null)).getString("code"))
    assertEquals("WRONG_ORIGIN", jsBase64(temp(1, 30, sha = true, sign = null)).getString("code"))
    assertEquals(21L, GenUiSurfaces.peek(surface)!!.snapshot.nodes["temp"]!!.props["value"])
    GenUiSurfaces.reset(surface)
    assertNull(GenUiSurfaces.owner(surface))
    assertTrue(js(snapshot(sign = null)).getBoolean("ok"))
    assertEquals(GenUiOrigin.JS, GenUiSurfaces.owner(surface))
    val refused = GenUiSurfaces.commitDirectBytes(surface, temp(1, 40), trust)
    assertEquals("WRONG_ORIGIN", refused.code)
    assertEquals(1L, refused.revision)
    GenUiSurfaces.reset(surface)
  }

  @Test fun `a forged direct frame cannot take a surface away from JS, even before JS committed`() {
    val forged = snapshot(sign = signer(KeyPairGenerator.getInstance("Ed25519").generateKeyPair()))
    assertEquals("UNTRUSTED_KEY", GenUiSurfaces.commitDirectBytes(surface, forged, trust).code)
    assertTrue(js(snapshot(sign = null)).getBoolean("ok"))
    GenUiSurfaces.reset(surface)
  }

  @Test fun `binary JS entry skips the in-process SHA trailer, the base64 entry still requires it`() {
    val bare = snapshot(sign = null)
    assertEquals("SHA_REQUIRED", jsBase64(bare).getString("code"))
    assertNull("a refused frame claims nothing", GenUiSurfaces.owner(surface))
    assertTrue(js(bare).getBoolean("ok"))
    // A trailer that is present is still checked on the binary entry.
    val corrupt = temp(1, 25, sha = true, sign = null).also { it[8] = (it[8].toInt() xor 1).toByte() }
    assertEquals("SHA_MISMATCH", js(corrupt).getString("code"))
    assertTrue(jsBase64(temp(1, 25, sha = true, sign = null)).getBoolean("ok"))
    assertEquals(25L, GenUiSurfaces.peek(surface)!!.snapshot.nodes["temp"]!!.props["value"])
    // A signature on the binary entry is verified too (no anchors in-process → untrusted).
    assertEquals("UNTRUSTED_KEY", js(temp(2, 26)).getString("code"))
    GenUiSurfaces.reset(surface)
  }

  @Test fun `racing lanes on an unowned surface - exactly one wins, the other is refused from then on`() {
    repeat(50) { round ->
      val id = "$surface/race$round"
      val start = CountDownLatch(1)
      val pool = Executors.newFixedThreadPool(2)
      val direct = pool.submit<GenUiDirectResult> { start.await(); GenUiSurfaces.commitDirectBytes(id, snapshot(), trust) }
      val fromJs = pool.submit<String> { start.await(); GenUiSurfaces.commitBytes(id, snapshot(sign = null)) }
      start.countDown()
      val directOk = direct.get(5, TimeUnit.SECONDS).ok
      val jsOk = JSONObject(fromJs.get(5, TimeUnit.SECONDS)).getBoolean("ok")
      pool.shutdownNow()
      assertTrue("exactly one lane wins (direct=$directOk js=$jsOk)", directOk xor jsOk)
      assertEquals(if (directOk) GenUiOrigin.DIRECT else GenUiOrigin.JS, GenUiSurfaces.owner(id))
      assertEquals(1L, GenUiSurfaces.peek(id)!!.snapshot.revision)
      GenUiSurfaces.reset(id)
    }
  }

  @Test fun `system ingress reads anchors from trust files only and refuses everything without them`() {
    val dir = Files.createTempDirectory("genui-trust").toFile()
    try {
      val missing = GenUiDirectIngress.system(listOf(File(dir, "absent.json").path))
      assertEquals("NO_TRUST_ANCHORS", missing.commit(surface, snapshot()).code)
      val broken = File(dir, "broken.json").apply { writeText("{not json") }
      val good = File(dir, "trust.json").apply {
        val keys = org.json.JSONArray().put(JSONObject().put("keyId", TrustAnchors.keyId(pair.public.encoded)).put("spki", Base64.getEncoder().encodeToString(pair.public.encoded)))
        writeText(JSONObject().put("schema", "haipro.hot-bundle-trust/1").put("keys", keys).toString())
      }
      val ingress = GenUiDirectIngress.system(listOf(broken.path, good.path))
      assertEquals(setOf(TrustAnchors.keyId(pair.public.encoded)), ingress.trustedKeyIds)
      assertTrue(ingress.commit(surface, snapshot()).ok)
      assertTrue(ingress.commit(surface, temp(1, 23)).ok)
      assertEquals("SIGNATURE_REQUIRED", ingress.commit(surface, temp(2, 24, sha = true, sign = null)).code)
    } finally {
      dir.deleteRecursively()
      GenUiSurfaces.reset(surface)
    }
  }

  /** JVM bench of the three entries for a one-prop patch (prints p50/p95; the device bench is separate). */
  @Test fun `bench - direct signed bytes vs JS base64 vs JS bytes for a one-prop patch`() {
    fun bench(label: String, rounds: Int, setup: (String) -> Unit, frame: (Long) -> ByteArray, commit: (String, ByteArray) -> Boolean): Pair<Double, Double> {
      val id = "$surface/bench-$label"
      setup(id)
      val frames = (1..rounds.toLong()).map { frame(it) }
      val nanos = LongArray(rounds)
      for (i in 0 until rounds) {
        val t0 = System.nanoTime()
        assertTrue(label, commit(id, frames[i]))
        nanos[i] = System.nanoTime() - t0
      }
      GenUiSurfaces.reset(id)
      // Drop the first quarter as JIT warm-up.
      val tail = nanos.copyOfRange(rounds / 4, rounds).also { it.sort() }
      val p50 = tail[tail.size / 2] / 1000.0
      val p95 = tail[(tail.size * 95) / 100] / 1000.0
      println("genui-bench $label p50=${"%.1f".format(p50)}us p95=${"%.1f".format(p95)}us")
      return p50 to p95
    }
    val rounds = 2000
    val base64 = bench("js-base64-sha", rounds, { GenUiSurfaces.commit(it, Base64.getEncoder().encodeToString(snapshot(sha = true, sign = null))) },
      { temp(it, it, sha = true, sign = null) }) { id, bytes -> JSONObject(GenUiSurfaces.commit(id, Base64.getEncoder().encodeToString(bytes))).getBoolean("ok") }
    val bytes = bench("js-bytes-nosha", rounds, { GenUiSurfaces.commitBytes(it, snapshot(sign = null)) },
      { temp(it, it, sign = null) }) { id, frame -> JSONObject(GenUiSurfaces.commitBytes(id, frame)).getBoolean("ok") }
    val direct = bench("direct-ed25519", rounds, { GenUiSurfaces.commitDirectBytes(it, snapshot(), trust) },
      { temp(it, it) }) { id, frame -> GenUiSurfaces.commitDirectBytes(id, frame, trust).ok }
    // Loose bounds: a regression guard, not a device number.
    assertTrue("js bytes p50 ${bytes.first}us", bytes.first < 1000.0)
    assertTrue("js base64 p50 ${base64.first}us", base64.first < 1000.0)
    assertTrue("direct p50 ${direct.first}us", direct.first < 5000.0)
  }
}
