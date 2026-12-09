package org.agentos.agent.bridge.genui

import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import kotlin.random.Random
import org.agentos.agent.bridge.hotbundle.TrustAnchors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Small builder shared by the engine, renderer and benchmark tests. */
object Trees {
  fun node(type: GenUiType, props: Map<String, Any?> = emptyMap(), vararg children: String) = GenUiNode(type, props, children.toList())

  /** Snapshot frame for [nodes] rooted at [root], in the canonical pre-order. */
  fun snapshot(root: String, nodes: Map<String, GenUiNode>, target: Long = 1): GenUiFrame {
    val ops = ArrayList<GenUiOp>().apply { add(GenUiOp.SetRoot(root)) }
    fun visit(id: String) {
      val n = nodes.getValue(id)
      ops += GenUiOp.Upsert(id, n.type, n.props, n.children)
      n.children.forEach(::visit)
    }
    visit(root)
    return GenUiFrame(0, target, ops)
  }

  /** A negative-one-screen feed: [cards] cards × ([rows] metric rows + title + button) ≈ 6·cards·rows nodes. */
  fun feed(cards: Int, rows: Int): Pair<String, Map<String, GenUiNode>> {
    val nodes = LinkedHashMap<String, GenUiNode>()
    val cardIds = (0 until cards).map { "c$it" }
    nodes["feed"] = GenUiNode(GenUiType.List, mapOf("gap" to 12L), cardIds)
    for (c in 0 until cards) {
      val rowIds = (0 until rows).map { "c$c.r$it" }
      nodes["c$c"] = GenUiNode(GenUiType.Column, mapOf("gap" to 8L, "style" to mapOf("background" to "\$surface.card", "padding" to "\$space.md")), listOf("c$c.title") + rowIds + "c$c.go")
      nodes["c$c.title"] = node(GenUiType.Text, mapOf("text" to "卡片 $c", "variant" to "title"))
      for (r in 0 until rows) {
        val base = "c$c.r$r"
        nodes[base] = GenUiNode(GenUiType.Row, mapOf("gap" to 6L), listOf("$base.m", "$base.p", "$base.b"))
        nodes["$base.m"] = node(GenUiType.Metric, mapOf("label" to "指标 $r", "value" to r.toLong(), "unit" to "%"))
        nodes["$base.p"] = node(GenUiType.Progress, mapOf("value" to 0.5))
        nodes["$base.b"] = node(GenUiType.Badge, mapOf("text" to "OK", "tone" to "\$tone.positive"))
      }
      nodes["c$c.go"] = node(GenUiType.Button, mapOf("label" to "打开", "on" to mapOf("press" to mapOf("action" to "open_card", "params" to mapOf("id" to c.toLong())))))
    }
    return "feed" to nodes
  }
}

class GenUiPatchEngineTest {
  private val card = mapOf(
    "card" to Trees.node(GenUiType.Column, mapOf("gap" to 8L), "title", "list"),
    "title" to Trees.node(GenUiType.Text, mapOf("text" to "Hello")),
    "list" to Trees.node(GenUiType.List, emptyMap(), "a", "b", "c"),
    "a" to Trees.node(GenUiType.Text, mapOf("text" to "A")),
    "b" to Trees.node(GenUiType.Text, mapOf("text" to "B")),
    "c" to Trees.node(GenUiType.Text, mapOf("text" to "C")),
  )

  private fun start(): GenUiSnapshot = GenUiPatchEngine.apply(GenUiSnapshot.EMPTY, Trees.snapshot("card", card)).snapshot
  private fun patch(base: GenUiSnapshot, vararg ops: GenUiOp) = GenUiPatchEngine.apply(base, GenUiFrame(base.revision, base.revision + 1, ops.toList()))

  @Test fun `binary encode-decode round trip keeps every value kind exact`() {
    val props = mapOf(
      "style" to mapOf("background" to "#FF112233", "padding" to 12L, "opacity" to 0.5, "visible" to true),
      "text" to "混合 text 🚀", "variant" to "title", "maxLines" to 3L,
    )
    val frame = GenUiFrame(0, 1, listOf(GenUiOp.SetRoot("t"), GenUiOp.Upsert("t", GenUiType.Text, props, emptyList())))
    val bytes = GenUiAstCodec.encode(frame)
    val back = GenUiAstCodec.decode(bytes).frame
    assertEquals(frame, back)
    val metric = GenUiFrame(4, 9, listOf(GenUiOp.PatchProps("m", mapOf("value" to -9007199254740991L, "delta" to -0.125, "unit" to null), listOf("tone", "label"))))
    val metricBack = GenUiAstCodec.decode(GenUiAstCodec.encode(metric)).frame
    assertEquals(GenUiOp.PatchProps("m", mapOf("value" to -9007199254740991L, "delta" to -0.125, "unit" to null), listOf("label", "tone")), metricBack.ops.single())
    assertEquals(4L, metricBack.base)
    // Integral doubles are integers on the wire (JS cannot tell 2.0 from 2).
    val normalized = GenUiAstCodec.decode(GenUiAstCodec.encode(GenUiFrame(0, 1, listOf(GenUiOp.PatchProps("x", mapOf("value" to 2.0), emptyList()))))).frame
    assertEquals(2L, (normalized.ops.single() as GenUiOp.PatchProps).set["value"])
  }

  @Test fun `limits - more than 32 levels, frames over 256 KB and malformed props are refused by the encoder too`() {
    var deep: Any? = null
    repeat(33) { deep = listOf(deep) }
    assertEquals("TOO_DEEP", GenUiFixture.code { GenUiAstCodec.encode(GenUiFrame(0, 1, listOf(GenUiOp.PatchProps("x", mapOf("testId" to deep), emptyList())))) })
    val big = (0 until 80).map { GenUiOp.Upsert("t$it", GenUiType.Text, mapOf("text" to "x".repeat(4000) + it), emptyList()) }
    assertEquals("TOO_LARGE", GenUiFixture.code { GenUiAstCodec.encode(GenUiFrame(0, 1, big)) })
    assertEquals("UNKNOWN_PROP", GenUiFixture.code { GenUiAstCodec.encode(GenUiFrame(0, 1, listOf(GenUiOp.Upsert("x", GenUiType.Box, mapOf("onClick" to "js"), emptyList())))) })
    assertEquals("BAD_ACTION", GenUiFixture.code { GenUiAstCodec.encode(GenUiFrame(0, 1, listOf(GenUiOp.Upsert("x", GenUiType.Button, mapOf("on" to mapOf("press" to mapOf("action" to "Run JS"))), emptyList())))) })
    assertEquals("BAD_STRING", GenUiFixture.code { GenUiAstCodec.encode(GenUiFrame(0, 1, listOf(GenUiOp.Upsert("x", GenUiType.Text, mapOf("text" to "a\uD800"), emptyList())))) })
    assertEquals("BAD_VALUE", GenUiFixture.code { GenUiAstCodec.encode(GenUiFrame(0, 1, listOf(GenUiOp.PatchProps("x", mapOf("testId" to Double.NaN), emptyList())))) })
    assertEquals("TOO_LARGE", GenUiFixture.code { GenUiAstCodec.decode(ByteArray(GenUiLimits.MAX_FRAME_BYTES + 1)) })
    for (cut in listOf(1, 3, 10)) {
      val bytes = GenUiAstCodec.encode(Trees.snapshot("card", card), sha256 = false)
      assertEquals("TRUNCATED", GenUiFixture.code { GenUiAstCodec.decode(bytes.copyOf(bytes.size - cut)) })
    }
  }

  @Test fun `PATCH_PROPS touches one node and shares every other node with the previous snapshot`() {
    val before = start()
    val result = patch(before, GenUiOp.PatchProps("b", mapOf("text" to "B2", "tone" to "\$tone.warning"), emptyList()))
    val after = result.snapshot
    assertEquals("B2", after["b"]!!.props["text"])
    assertEquals("B", before["b"]!!.props["text"])
    for (id in listOf("card", "title", "list", "a", "c")) assertSame(id, before[id], after[id])
    assertEquals(listOf(PropsChange("b", mapOf("text" to "B2", "tone" to "\$tone.warning"), emptyList())), result.diff.props)
    assertEquals(1, result.diff.changeCount)
    assertEquals(1L, result.diff.baseRevision)
    assertEquals(2L, result.diff.revision)
  }

  @Test fun `UPSERT, REORDER and REMOVE produce the minimal diff`() {
    val s1 = start()
    val inserted = patch(s1, GenUiOp.Upsert("d", GenUiType.Badge, mapOf("text" to "D"), emptyList()), GenUiOp.Reorder("list", listOf("a", "d", "b", "c")))
    assertEquals(listOf("d"), inserted.diff.created)
    assertEquals(listOf(ChildrenChange("list", listOf("a", "d", "b", "c"))), inserted.diff.childrenChanged)
    assertEquals("list", inserted.snapshot.parentOf("d"))

    val reordered = patch(inserted.snapshot, GenUiOp.Reorder("list", listOf("c", "b", "d", "a")))
    assertEquals(1, reordered.diff.changeCount)
    assertTrue(reordered.diff.created.isEmpty() && reordered.diff.removed.isEmpty())

    val removed = patch(reordered.snapshot, GenUiOp.Remove("list"))
    assertEquals(setOf("list", "a", "b", "c", "d"), removed.diff.removed.toSet())
    assertEquals(listOf(ChildrenChange("card", listOf("title"))), removed.diff.childrenChanged)
    assertEquals(2, removed.snapshot.size)
    assertNull(removed.snapshot.parentOf("a"))

    val replaced = patch(s1, GenUiOp.Upsert("title", GenUiType.Badge, mapOf("text" to "Hello"), emptyList()))
    assertEquals(listOf("title"), replaced.diff.replaced)
    assertTrue(replaced.diff.props.isEmpty())

    val unset = patch(s1, GenUiOp.PatchProps("card", emptyMap(), listOf("gap")))
    assertEquals(listOf(PropsChange("card", emptyMap(), listOf("gap"))), unset.diff.props)
    // A frame whose ops cancel out reports nothing.
    val noop = patch(s1, GenUiOp.PatchProps("a", mapOf("text" to "Z"), emptyList()), GenUiOp.PatchProps("a", mapOf("text" to "A"), emptyList()))
    assertTrue(noop.diff.isEmpty)
  }

  @Test fun `a snapshot frame resent over the same tree re-uses every node and reports nothing`() {
    val s1 = start()
    val again = GenUiPatchEngine.apply(s1, Trees.snapshot("card", card, target = 7))
    assertTrue(again.diff.isEmpty)
    assertEquals(7L, again.snapshot.revision)
    val other = GenUiPatchEngine.apply(s1, Trees.snapshot("solo", mapOf("solo" to Trees.node(GenUiType.Text, mapOf("text" to "x"))), target = 8))
    assertTrue(other.diff.rootChanged)
    assertEquals(setOf("card", "title", "list", "a", "b", "c"), other.diff.removed.toSet())
    assertEquals(listOf("solo"), other.diff.created)
  }

  @Test fun `refused frames are atomic - earlier ops of the same frame never leak`() {
    val store = GenUiAstStore()
    store.commit(GenUiAstCodec.encode(Trees.snapshot("card", card)))
    val before = store.snapshot
    val bad = GenUiFrame(1, 2, listOf(GenUiOp.PatchProps("a", mapOf("text" to "changed"), emptyList()), GenUiOp.Remove("card")))
    assertEquals("REMOVE_ROOT", GenUiFixture.code { store.commit(GenUiAstCodec.encode(bad)) })
    assertSame(before, store.snapshot)
    assertEquals("A", store.snapshot["a"]!!.props["text"])
    assertEquals("STALE_BASE", GenUiFixture.code { store.commit(GenUiAstCodec.encode(GenUiFrame(5, 6, listOf(GenUiOp.PatchProps("a", emptyMap(), listOf("text")))))) })
    assertEquals("MULTI_PARENT", GenUiFixture.code { GenUiPatchEngine.apply(before, GenUiFrame(1, 2, listOf(GenUiOp.Reorder("card", listOf("title", "list", "a"))))) })
    assertEquals("ORPHAN", GenUiFixture.code { GenUiPatchEngine.apply(before, GenUiFrame(1, 2, listOf(GenUiOp.Reorder("list", listOf("a", "b"))))) })
    assertEquals("LEAF_CHILDREN", GenUiFixture.code { GenUiPatchEngine.apply(before, GenUiFrame(1, 2, listOf(GenUiOp.Upsert("x", GenUiType.Text, emptyMap(), emptyList()), GenUiOp.Upsert("a", GenUiType.Text, emptyMap(), listOf("x"))))) })
    assertEquals("CYCLE", GenUiFixture.code { GenUiPatchEngine.apply(before, GenUiFrame(1, 2, listOf(GenUiOp.Upsert("p", GenUiType.Box, emptyMap(), listOf("q")), GenUiOp.Upsert("q", GenUiType.Box, emptyMap(), listOf("p"))))) })
    val rejected = store.probe.toJson().getJSONObject("rejected")
    assertEquals(mapOf("REMOVE_ROOT" to 1, "STALE_BASE" to 1), rejected.keys().asSequence().associateWith { rejected.getInt(it) })
  }

  @Test fun `depth limit - 32 levels pass, attaching one more level anywhere is refused`() {
    val chain = LinkedHashMap<String, GenUiNode>()
    for (i in 0 until 32) chain["n$i"] = Trees.node(GenUiType.Column, emptyMap(), *(if (i < 31) arrayOf("n${i + 1}") else emptyArray()))
    val s = GenUiPatchEngine.apply(GenUiSnapshot.EMPTY, Trees.snapshot("n0", chain)).snapshot
    assertEquals(32, s.size)
    val tooDeep = GenUiFrame(1, 2, listOf(GenUiOp.Upsert("leaf", GenUiType.Text, emptyMap(), emptyList()), GenUiOp.Reorder("n31", listOf("leaf"))))
    assertEquals("TOO_DEEP", GenUiFixture.code { GenUiPatchEngine.apply(s, tooDeep) })
    // A deep subtree grafted near the root is measured as a whole.
    val graft = (0 until 31).map { GenUiOp.Upsert("g$it", GenUiType.Box, emptyMap(), if (it < 30) listOf("g${it + 1}") else emptyList()) }
    assertEquals("TOO_DEEP", GenUiFixture.code { GenUiPatchEngine.apply(s, GenUiFrame(1, 2, graft + GenUiOp.Reorder("n1", listOf("n2", "g0")))) })
  }

  @Test fun `node budget - more than 4096 nodes is refused`() {
    val ids = (0 until 1024).map { "x$it" }
    val ops = ArrayList<GenUiOp>().apply {
      add(GenUiOp.SetRoot("r"))
      add(GenUiOp.Upsert("r", GenUiType.Column, emptyMap(), (0 until 5).map { "col$it" }))
      for (c in 0 until 5) {
        add(GenUiOp.Upsert("col$c", GenUiType.Column, emptyMap(), ids.map { "$it.$c" }))
        for (id in ids) add(GenUiOp.Upsert("$id.$c", GenUiType.Divider, emptyMap(), emptyList()))
      }
    }
    assertEquals("LIMIT", GenUiFixture.code { GenUiPatchEngine.apply(GenUiSnapshot.EMPTY, GenUiFrame(0, 1, ops)) })
  }

  @Test fun `module entry refuses oversized base64 before decoding and reports refusals as JSON`() {
    assertEquals(349_528, GenUiSurfaces.MAX_FRAME_BASE64)
    val huge = org.json.JSONObject(GenUiSurfaces.commit("test/huge", "A".repeat(GenUiSurfaces.MAX_FRAME_BASE64 + 4)))
    assertEquals("TOO_LARGE", huge.getString("code"))
    assertEquals("BAD_BASE64", org.json.JSONObject(GenUiSurfaces.commit("test/huge", "not base64!")).getString("code"))
    val ok = org.json.JSONObject(GenUiSurfaces.commit("test/ok", java.util.Base64.getEncoder().encodeToString(GenUiAstCodec.encode(Trees.snapshot("card", card)))))
    assertTrue(ok.getBoolean("ok"))
    assertEquals("BAD_SURFACE", org.json.JSONObject(GenUiSurfaces.commit("bad surface id", "")).getString("code"))
    GenUiSurfaces.reset("test/ok")
  }

  @Test fun `Kotlin-signed frames verify with an M1_1 key id and only that key`() {
    val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val keyId = MessageDigest.getInstance("SHA-256").digest(pair.public.encoded).copyOf(8)
    val signer = GenUiAstCodec.Signer { bytes ->
      keyId to Signature.getInstance("Ed25519").run { initSign(pair.private); update(bytes); sign() }
    }
    val bytes = GenUiAstCodec.encode(Trees.snapshot("card", card), signer = signer)
    val verifier = GenUiFrameVerifier(TrustAnchors.fromSpki(pair.public.encoded), requireSignature = true)
    GenUiAstStore(verifier).commit(bytes)
    val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    assertEquals("UNTRUSTED_KEY", GenUiFixture.code { GenUiAstStore(GenUiFrameVerifier(TrustAnchors.fromSpki(other.public.encoded), true)).commit(bytes) })
    val flipped = bytes.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
    assertEquals("SHA_MISMATCH", GenUiFixture.code { GenUiAstStore(verifier).commit(flipped) })
  }

  @Test fun `persistent map behaves like a HashMap under random puts, removes and hash collisions`() {
    val random = Random(42)
    var map = PersistentNodeMap.empty<String>()
    val reference = HashMap<String, String>()
    val history = ArrayList<Pair<PersistentNodeMap<String>, Map<String, String>>>()
    // "Aa" / "BB" collide on String.hashCode, so collision nodes get exercised.
    val keys = (0 until 300).map { "k$it" } + listOf("Aa", "BB", "AaAa", "BBBB", "AaBB", "BBAa")
    repeat(5000) { step ->
      val key = keys[random.nextInt(keys.size)]
      if (random.nextInt(3) == 0) { map = map.remove(key); reference.remove(key) }
      else { val value = "v$step"; map = map.put(key, value); reference[key] = value }
      if (step % 500 == 0) history += map to HashMap(reference)
      assertEquals(reference.size, map.size)
    }
    for (key in keys) assertEquals(key, reference[key], map[key])
    assertEquals(reference, map.toMap())
    // Old versions are untouched by later writes.
    for ((old, expected) in history) assertEquals(expected, old.toMap())
    assertSame(map, map.remove("absent-key"))
    val k = keys.first { reference.containsKey(it) }
    assertSame(map, map.put(k, reference.getValue(k)))
    assertNotSame(map, map.put(k, "other"))
    assertFalse(map.remove(k).containsKey(k))
  }
}
