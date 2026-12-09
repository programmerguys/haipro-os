package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.util.Base64
import java.util.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HotBundleVerifierTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val verifier = HotBundleVerifier(signer.trust)
  private val bundle = bundleBytes("v1")

  private fun rejected(code: String, block: () -> Unit) {
    try {
      block()
      fail("expected $code")
    } catch (e: HotBundleRejected) {
      assertEquals(e.message, code, e.code)
    }
  }

  @Test fun aValidEnvelopeVerifies() {
    val manifest = verifier.verifyEnvelope(signer.envelope("build-1", bundle, rollbackIndex = 7))
    assertEquals("build-1", manifest.buildId)
    assertEquals(7L, manifest.rollbackIndex)
    assertEquals(sha256Hex(bundle), manifest.sha256)
    assertEquals(signer.keyId, manifest.keyId)
  }

  @Test fun ed25519FailuresAreRefused() {
    val payload = signer.payload("build-1", bundle)
    val good = JSONObject(String(signer.sign(payload)))
    // Payload edited after signing.
    val edited = JSONObject(good.toString()).put("payload", payload.replace("build-1", "build-2"))
    rejected("BAD_SIGNATURE") { verifier.verifyEnvelope(edited.toString().toByteArray()) }
    // A different key claiming the trusted key id.
    val impostor = TestSigner()
    rejected("BAD_SIGNATURE") { verifier.verifyEnvelope(impostor.sign(payload, keyId = signer.keyId)) }
    // A different key under its own id.
    rejected("UNTRUSTED_KEY") { verifier.verifyEnvelope(impostor.envelope("build-1", bundle)) }
    // Weaker algorithm requested by the manifest itself.
    rejected("UNSUPPORTED_ALG") { verifier.verifyEnvelope(signer.sign(payload, alg = "hmac-sha256")) }
    // Truncated signature.
    val sig = good.getJSONObject("signature")
    val truncated = JSONObject(good.toString()).put("signature", JSONObject(sig.toString()).put("value", Base64.getEncoder().encodeToString(ByteArray(32))))
    rejected("BAD_SIGNATURE") { verifier.verifyEnvelope(truncated.toString().toByteArray()) }
    rejected("NO_TRUST") { HotBundleVerifier(TrustAnchors.EMPTY).verifyEnvelope(signer.envelope("build-1", bundle)) }
  }

  /** Property: any single-byte corruption of a signed envelope is refused (never accepted as valid). */
  @Test fun everySingleByteCorruptionIsRejected() {
    val envelope = signer.envelope("build-prop", bundle, rollbackIndex = 3)
    val random = Random(20261209)
    repeat(300) {
      val copy = envelope.copyOf()
      val at = random.nextInt(copy.size)
      val flip = (1 + random.nextInt(255)).toByte()
      copy[at] = (copy[at].toInt() xor flip.toInt()).toByte()
      try {
        val manifest = verifier.verifyEnvelope(copy)
        // A flip inside insignificant JSON whitespace/escapes could keep the same signed bytes; then the
        // parsed result must be identical to the original.
        assertEquals("build-prop", manifest.buildId)
        assertEquals(3L, manifest.rollbackIndex)
      } catch (_: HotBundleRejected) {
      }
    }
  }

  @Test fun payloadGatesRejectBadFields() {
    rejected("ABI_TOO_NEW") { verifier.verifyEnvelope(signer.envelope("b", bundle, minAbi = HotBundleAbi.HOST + 1)) }
    for (id in listOf("../escape", ".", "..", ".hidden", "-x", "_x", "a/b", "x".repeat(65))) {
      rejected("MALFORMED") { verifier.verifyEnvelope(signer.envelope(id, bundle)) }
    }
    verifier.verifyEnvelope(signer.envelope("a" + "x".repeat(63), bundle))
    rejected("MALFORMED") { verifier.verifyEnvelope(signer.sign(signer.payload("b", bundle).replace(HotBundleManifest.BUNDLE_FILE, "other.bundle"))) }
    rejected("MALFORMED") { verifier.verifyEnvelope(signer.envelope("b", bundle, drill = "format-disk")) }
    rejected("MALFORMED") { verifier.verifyEnvelope(signer.sign(signer.payload("b", bundle, size = HotBundleManifest.MAX_BUNDLE_BYTES + 1))) }
    rejected("MALFORMED") { verifier.verifyEnvelope("{not json".toByteArray()) }
  }

  @Test fun admissionEnforcesRollbackIndexAndQuarantine() {
    val manifest = verifier.verifyEnvelope(signer.envelope("b4", bundle, rollbackIndex = 4))
    verifier.checkAdmission(manifest, rollbackFloor = 4, quarantined = emptySet())
    rejected("ROLLBACK") { verifier.checkAdmission(manifest, rollbackFloor = 5, quarantined = emptySet()) }
    rejected("QUARANTINED") { verifier.checkAdmission(manifest, rollbackFloor = 0, quarantined = setOf("b4")) }
  }

  @Test fun bundleBytesMustMatchTheSignedDigest() {
    val manifest = verifier.verifyEnvelope(signer.envelope("b", bundle))
    val file = File(tmp.root, "bundle").apply { writeBytes(bundle) }
    verifier.checkBundle(manifest, file)
    file.writeBytes(bundle.copyOf().also { it[100] = (it[100] + 1).toByte() })
    rejected("SHA_MISMATCH") { verifier.checkBundle(manifest, file) }
    file.writeBytes(bundle + 1)
    rejected("SIZE_MISMATCH") { verifier.checkBundle(manifest, file) }
  }

  @Test fun trustFileKeyIdMustMatchItsKey() {
    val spki = Base64.getEncoder().encodeToString(signer.spki)
    val ok = TrustAnchors.parse("""{"schema":"haipro.hot-bundle-trust/1","keys":[{"keyId":"${signer.keyId}","spki":"$spki"}]}""")
    assertTrue(signer.keyId in ok.ids)
    try {
      TrustAnchors.parse("""{"schema":"haipro.hot-bundle-trust/1","keys":[{"keyId":"ed25519:0000000000000000","spki":"$spki"}]}""")
      fail("mismatched key id accepted")
    } catch (_: IllegalArgumentException) {
    }
  }

  /**
   * Cross-implementation check: an envelope produced by the Python publisher
   * (flavors/haipro/ota/hot-bundle-publish.py via otalib + openssl) verifies here. The fixture carries
   * only the public key; its throwaway private key was discarded after signing.
   */
  @Test fun pythonPublisherEnvelopeVerifies() {
    val dir = File(javaClass.classLoader!!.getResource("hotbundle/python-signed/manifest.json")!!.toURI()).parentFile
    val trust = TrustAnchors.parse(File(dir, "trust.json").readText())
    val manifest = HotBundleVerifier(trust).verifyEnvelope(File(dir, "manifest.json").readBytes())
    assertEquals("py-fixture-1", manifest.buildId)
    HotBundleVerifier(trust).checkBundle(manifest, File(dir, HotBundleManifest.BUNDLE_FILE))
    rejected("UNTRUSTED_KEY") { verifier.verifyEnvelope(File(dir, "manifest.json").readBytes()) }
  }
}
