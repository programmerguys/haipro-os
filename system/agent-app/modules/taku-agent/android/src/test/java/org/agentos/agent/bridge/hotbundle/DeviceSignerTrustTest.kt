// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceSignerTrustTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val buildId = "factory-" + "f".repeat(48)
  private val gateway = DeviceSignerTrust.Gateway(true, "org.agentos.assistant.agent-gateway",
    "org.agentos.assistant", 1000, true, true, "3".repeat(64))

  private fun pin() = JSONObject().put("authority", gateway.authority).put("baseBuildId", buildId)
    .put("certificateSha256", gateway.certificate)
  private fun trust() = JSONObject().put("schema", "haipro.hot-bundle-trust/1").put("keys", JSONArray())
  private fun base() = JSONObject().put("schema", "haipro.liveos-base/1").put("baseBuildId", buildId).put("hostAbi", 1)

  private fun apk(delegate: JSONObject? = pin(), metadata: JSONObject? = base()): File {
    val file = tmp.newFile()
    ZipOutputStream(file.outputStream()).use { out ->
      fun entry(name: String, data: JSONObject) {
        out.putNextEntry(ZipEntry(name))
        out.write(data.toString().toByteArray())
        out.closeEntry()
      }
      entry("assets/hot-bundle/trust.json", trust().put("deviceSigner", delegate))
      metadata?.let { entry("assets/liveos-base/base.json", it) }
    }
    return file
  }

  private fun response(
    keyId: String? = signer.keyId,
    spki: ByteArray = signer.spki,
    count: Int = 1,
    id: String = buildId,
    ok: Any = true,
  ): String {
    val keys = JSONArray()
    repeat(count) { keys.put(JSONObject().put("keyId", keyId).put("spki", Base64.getEncoder().encodeToString(spki))) }
    val body = JSONObject().put("baseBuildId", id).put("trust", trust().put("keys", keys))
    return JSONObject().put("ok", ok).put("result", body).toString()
  }

  @Test fun onlyMatchingSignedDelegateCanSupplyAKeyAndTheSlotVerifierStillApplies() {
    val keys = checkNotNull(DeviceSignerTrust.resolve(apk(), { gateway }) { response() })
    assertEquals(setOf(signer.keyId), keys.ids)
    val manager = HotBundleSlotManager(tmp.newFolder(), HotBundleVerifier(keys))
    val bytes = bundleBytes("content")
    val other = TestSigner()
    val rejected = manager.stage(other.envelope(buildId, bytes), bytes.stream()) as StageResult.Rejected
    assertEquals("UNTRUSTED_KEY", rejected.code)
    assertTrue(manager.stage(signer.envelope(buildId, bytes), bytes.stream()) is StageResult.Staged)
    val first = manager.resolveForLaunch()
    assertTrue(first.trial)
    assertEquals(buildId, first.buildId)
  }

  @Test fun noRequestForUnpinnedOrIncompatibleApks() {
    val invalid = listOf(
      apk(delegate = null), apk(metadata = null), apk(metadata = base().put("hostAbi", "1")),
      apk(metadata = base().put("hostAbi", 2)), apk(metadata = base().put("schema", "haipro.liveos-base/2")),
      apk(metadata = base().put("baseBuildId", buildId + "x")), apk(pin().put("authority", "redirect")),
      apk(pin().put("certificateSha256", "unverified")), apk(pin().put("baseBuildId", "factory-0"), base().put("baseBuildId", "factory-0")),
      apk(metadata = base().put("large", "x".repeat(8192))),
    )
    var calls = 0
    invalid.forEach { source ->
      assertNull(DeviceSignerTrust.bounded(2000) {
        DeviceSignerTrust.resolve(source, { calls++; gateway }) { calls++; response() }
      })
    }
    assertEquals(0, calls)
  }

  @Test fun checkIdentityBeforeAndAfterEveryRequest() {
    val source = apk()
    var calls = 0
    for (peer in listOf(null, gateway.copy(owner = false), gateway.copy(uid = 10000),
      gateway.copy(packageName = "org.other"), gateway.copy(authority = "other"),
      gateway.copy(sameSigner = false), gateway.copy(platformSigned = false), gateway.copy(certificate = "5".repeat(64)))) {
      assertNull(DeviceSignerTrust.resolve(source, { peer }) { calls++; response() })
    }
    assertEquals(0, calls)
    var current = gateway
    assertNull(DeviceSignerTrust.resolve(source, { current }) {
      current = gateway.copy(owner = false)
      response()
    })
  }

  @Test fun rejectMalformedAndUnboundResponses() {
    val source = apk()
    val malformed = listOf(null, "", "{}", response() + "{}", response() + "\u0000", response(ok = false),
      response(ok = "true"), response(keyId = null), response(count = 0), response(count = 2),
      response(id = "factory-" + "a".repeat(48)), response(keyId = TestSigner().keyId), response(spki = ByteArray(44)),
      response().replace("haipro.hot-bundle-trust/1", "not-trust").replace("haipro.hot-bundle-trust\\/1", "not-trust"),
      JSONObject(response()).put("resultUri", "content://other").toString(), "x".repeat(4097))
    malformed.forEach { invalid ->
      assertNull(DeviceSignerTrust.bounded(2000) { DeviceSignerTrust.resolve(source, { gateway }) { invalid } })
    }
  }

  @Test fun timeoutCannotChangeTrustAfterStartup() {
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val result = DeviceSignerTrust.bounded(75) {
      // A blocking provider may outlive cancellation; never hand its late result to the caller.
      try { release.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
      finished.countDown()
      signer.trust
    }
    release.countDown()
    assertNull(result)
    assertTrue(finished.await(2, TimeUnit.SECONDS))
  }
}
