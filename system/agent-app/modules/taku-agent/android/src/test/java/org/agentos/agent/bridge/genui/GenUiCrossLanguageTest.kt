package org.agentos.agent.bridge.genui

import java.util.Base64
import org.agentos.agent.bridge.hotbundle.TrustAnchors
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Loads the fixture the TypeScript compiler wrote (system/agent-app/scripts/genui-ast-fixtures.mjs). */
object GenUiFixture {
  val json: JSONObject by lazy {
    val stream = GenUiFixture::class.java.classLoader!!.getResourceAsStream("genui/cases.json") ?: error("genui/cases.json missing")
    JSONObject(stream.bufferedReader().readText())
  }

  fun bytes(hex: String): ByteArray = GenUiAstCodec.fromHex(hex)

  fun snapshotOf(hex: String): GenUiSnapshot = GenUiPatchEngine.apply(GenUiSnapshot.EMPTY, GenUiAstCodec.decode(bytes(hex)).frame).snapshot

  fun code(block: () -> Unit): String? = try { block(); null } catch (e: GenUiAstRejected) { e.code }
}

/**
 * TS compiler → binary frame → Kotlin engine. Every frame must decode, re-encode to the identical bytes,
 * and land on exactly the tree the TS side intended; every refusal must carry the same reason code.
 */
class GenUiCrossLanguageTest {
  private fun assertTree(expected: JSONObject, actual: GenUiSnapshot, name: String) {
    val (root, nodes) = GenUiAstCodec.treeFromJson(expected)
    assertEquals("$name root", root, actual.rootId)
    assertEquals("$name nodes", nodes, actual.toMap())
  }

  @Test fun `every TS case decodes, re-encodes byte for byte and converges on the TS result tree`() {
    val cases = GenUiFixture.json.getJSONArray("cases")
    assertTrue(cases.length() >= 12)
    for (i in 0 until cases.length()) {
      val case = cases.getJSONObject(i)
      val name = case.getString("name")
      val snapshotBytes = GenUiFixture.bytes(case.getString("snapshotHex"))
      val snapshotFrame = GenUiAstCodec.decode(snapshotBytes).frame
      assertArrayEquals("$name snapshot re-encode", snapshotBytes, GenUiAstCodec.encode(snapshotFrame))
      val start = GenUiPatchEngine.apply(GenUiSnapshot.EMPTY, snapshotFrame).snapshot
      assertTree(case.getJSONObject("before"), start, name)
      // Kotlin's own snapshot encoder agrees with the TS one.
      assertArrayEquals("$name kotlin snapshot", snapshotBytes, GenUiAstCodec.encode(start.toSnapshotFrame(1)))
      if (case.isNull("patchHex")) { assertEquals("no-op", name); continue }
      val patchBytes = GenUiFixture.bytes(case.getString("patchHex"))
      val decoded = GenUiAstCodec.decode(patchBytes)
      assertArrayEquals("$name patch re-encode", patchBytes, GenUiAstCodec.encode(decoded.frame))
      assertEquals(name, case.getJSONArray("patchOps").let { ops -> List(ops.length()) { ops.getString(it) } }, decoded.frame.ops.map { it.wireName })
      val after = GenUiPatchEngine.apply(start, decoded.frame)
      assertTree(case.getJSONObject("after"), after.snapshot, name)
      assertEquals(2L, after.snapshot.revision)
      // JSON debug form round-trips to the same bytes too.
      assertArrayEquals("$name json", patchBytes, GenUiAstCodec.encode(GenUiAstCodec.frameFromJson(JSONObject(GenUiAstCodec.frameToJson(decoded.frame).toString()))))
    }
  }

  @Test fun `malformed frames are refused with the same code as the TS decoder`() {
    val refusals = GenUiFixture.json.getJSONArray("decodeRefusals")
    assertTrue(refusals.length() >= 20)
    for (i in 0 until refusals.length()) {
      val entry = refusals.getJSONObject(i)
      val prefix = GenUiFixture.bytes(entry.getString("frameHex"))
      val bytes = prefix.copyOf(maxOf(entry.optInt("padTo", 0), prefix.size))
      val code = GenUiFixture.code { GenUiAstCodec.decode(bytes) }
      assertEquals(entry.getString("name"), entry.getString("code"), code)
    }
  }

  @Test fun `tree invariant violations are refused atomically with the same code`() {
    val refusals = GenUiFixture.json.getJSONArray("applyRefusals")
    for (i in 0 until refusals.length()) {
      val entry = refusals.getJSONObject(i)
      val name = entry.getString("name")
      val store = GenUiAstStore()
      store.commit(GenUiFixture.bytes(entry.getString("snapshotHex")))
      val before = store.snapshot
      val code = GenUiFixture.code { store.commit(GenUiFixture.bytes(entry.getString("frameHex"))) }
      if (entry.isNull("code")) {
        assertNull(name, code)
      } else {
        assertEquals(name, entry.getString("code"), code)
        assertTrue("$name keeps the previous snapshot", store.snapshot === before)
      }
    }
  }

  @Test fun `TS-signed frames verify against M1_1 trust anchors - tampered, unsigned and untrusted are refused`() {
    val signed = GenUiFixture.json.getJSONObject("signed")
    val trust = TrustAnchors.fromSpki(Base64.getDecoder().decode(signed.getString("spkiBase64")))
    val strict = GenUiFrameVerifier(trust, requireSignature = true)
    fun commit(verifier: GenUiFrameVerifier, hex: String) = GenUiFixture.code { GenUiAstStore(verifier).commit(GenUiFixture.bytes(hex)) }
    assertNull(commit(strict, signed.getString("signedHex")))
    assertEquals("BAD_SIGNATURE", commit(strict, signed.getString("tamperedHex")))
    assertEquals("SIGNATURE_REQUIRED", commit(strict, signed.getString("unsignedHex")))
    assertEquals("UNTRUSTED_KEY", commit(GenUiFrameVerifier(TrustAnchors.EMPTY, requireSignature = false), signed.getString("signedHex")))
    // Integrity-only surfaces still check a signature when one is present.
    assertEquals("BAD_SIGNATURE", commit(GenUiFrameVerifier(trust), signed.getString("tamperedHex")))
    assertNull(commit(GenUiFrameVerifier.INTEGRITY_ONLY, signed.getString("unsignedHex")))
    val noSha = GenUiAstCodec.encode(GenUiAstCodec.decode(GenUiFixture.bytes(signed.getString("unsignedHex"))).frame, sha256 = false)
    assertEquals("SHA_REQUIRED", GenUiFixture.code { GenUiAstStore().commit(noSha) })
    assertFalse(GenUiAstCodec.decode(noSha).hasSha)
  }

  @Test fun `fixture covers every op and primitive type`() {
    val ops = HashSet<String>()
    val types = HashSet<String>()
    val cases = GenUiFixture.json.getJSONArray("cases")
    for (i in 0 until cases.length()) {
      val case = cases.getJSONObject(i)
      for (key in listOf("snapshotHex", "patchHex")) {
        if (case.isNull(key)) continue
        for (op in GenUiAstCodec.decode(GenUiFixture.bytes(case.getString(key))).frame.ops) {
          ops += op.wireName
          if (op is GenUiOp.Upsert) types += op.type.name
        }
      }
    }
    assertEquals(setOf("SET_ROOT", "UPSERT_NODE", "PATCH_PROPS", "REMOVE_NODE", "REORDER_CHILDREN"), ops)
    assertEquals(GenUiType.entries.map { it.name }.toSet(), types)
  }
}
