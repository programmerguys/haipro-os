package org.agentos.agent.bridge.genui

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Records every view operation so tests can prove a patch touched only what changed. */
class RecordingAdapter : GenUiViewAdapter<RecordingAdapter.FakeView> {
  class FakeView(val id: String, var node: GenUiNode) {
    var children: List<FakeView> = emptyList()
    var parent: FakeView? = null
    val props = HashMap<String, Any?>(node.props)
  }

  val log = ArrayList<String>()
  var root: FakeView? = null

  override fun create(id: String, node: GenUiNode): FakeView { log += "create:$id"; return FakeView(id, node) }
  override fun patch(view: FakeView, node: GenUiNode, change: PropsChange) {
    log += "patch:${view.id}:${(change.set.keys + change.unset).sorted().joinToString(",")}"
    view.node = node
    view.props.putAll(change.set)
    change.unset.forEach(view.props::remove)
  }
  override fun setChildren(parent: FakeView, node: GenUiNode, children: List<FakeView>) {
    log += "children:${parent.id}"
    parent.children.forEach { if (it.parent === parent) it.parent = null }
    parent.children = children
    children.forEach { it.parent = parent }
  }
  override fun discard(view: FakeView) { log += "discard:${view.id}"; view.parent = null }
  override fun mountRoot(view: FakeView?) { log += "root:${view?.id}"; root = view }

  /** The tree as the screen shows it, for comparison with the store's snapshot. */
  fun dump(view: FakeView? = root): Map<String, GenUiNode> {
    val out = LinkedHashMap<String, GenUiNode>()
    fun visit(v: FakeView) {
      out[v.id] = GenUiNode(v.node.type, HashMap(v.props), v.children.map { it.id })
      v.children.forEach(::visit)
    }
    view?.let(::visit)
    return out
  }
}

class GenUiNativeRendererTest {
  private fun storeWithRenderer(): Triple<GenUiAstStore, GenUiNativeRenderer<RecordingAdapter.FakeView>, RecordingAdapter> {
    val store = GenUiAstStore()
    val adapter = RecordingAdapter()
    val renderer = GenUiNativeRenderer(adapter, store.probe)
    renderer.attach(store)
    return Triple(store, renderer, adapter)
  }

  private fun assertScreenMatches(store: GenUiAstStore, adapter: RecordingAdapter) {
    assertEquals(store.snapshot.toMap(), adapter.dump())
  }

  @Test fun `one-prop patch updates exactly one view - no create, no re-layout, no rebuild`() {
    val (store, renderer, adapter) = storeWithRenderer()
    val (root, nodes) = Trees.feed(cards = 4, rows = 5)
    store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes)))
    assertScreenMatches(store, adapter)
    val created = adapter.log.count { it.startsWith("create:") }
    assertEquals(nodes.size, created)
    adapter.log.clear()

    store.commit(GenUiAstCodec.encode(GenUiFrame(1, 2, listOf(GenUiOp.PatchProps("c2.r3.m", mapOf("value" to 88L), emptyList())))))
    assertEquals(listOf("patch:c2.r3.m:value"), adapter.log)
    assertEquals(88L, renderer.viewOf("c2.r3.m")!!.props["value"])
    assertEquals(1, renderer.mounts)
    assertScreenMatches(store, adapter)
  }

  @Test fun `structural patches re-sync only the affected parents and keep the screen equal to the store`() {
    val (store, renderer, adapter) = storeWithRenderer()
    val (root, nodes) = Trees.feed(cards = 2, rows = 2)
    store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes)))
    val title = renderer.viewOf("c0.title")
    adapter.log.clear()

    // insert + reorder
    val c1 = store.snapshot["c1"]!!
    store.commit(GenUiAstCodec.encode(GenUiFrame(1, 2, listOf(
      GenUiOp.Upsert("c1.note", GenUiType.Text, mapOf("text" to "新"), emptyList()),
      GenUiOp.Reorder("c1", listOf("c1.note") + c1.children.reversed()),
    ))))
    assertEquals(listOf("create:c1.note", "children:c1"), adapter.log)
    assertScreenMatches(store, adapter)
    adapter.log.clear()

    // remove a subtree: views discarded, parent re-synced, siblings untouched
    store.commit(GenUiAstCodec.encode(GenUiFrame(2, 3, listOf(GenUiOp.Remove("c1.r0")))))
    assertEquals(setOf("discard:c1.r0", "discard:c1.r0.m", "discard:c1.r0.p", "discard:c1.r0.b", "children:c1"), adapter.log.toSet())
    assertScreenMatches(store, adapter)
    adapter.log.clear()

    // type change: the replaced view is re-attached to its unchanged parent
    store.commit(GenUiAstCodec.encode(GenUiFrame(3, 4, listOf(GenUiOp.Upsert("c0.title", GenUiType.Badge, mapOf("text" to "卡片 0"), emptyList())))))
    assertEquals(listOf("discard:c0.title", "create:c0.title", "children:c0"), adapter.log)
    assertTrue(renderer.viewOf("c0.title") !== title)
    assertScreenMatches(store, adapter)
    assertEquals(1, renderer.mounts)
  }

  @Test fun `a diff for another base revision re-mounts from its own snapshot instead of drifting`() {
    val (store, renderer, adapter) = storeWithRenderer()
    val (root, nodes) = Trees.feed(cards = 1, rows = 1)
    store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes)))
    // Skip a diff: the next one is based on a revision the screen never showed.
    val skipped = GenUiPatchEngine.apply(store.snapshot, GenUiFrame(1, 2, listOf(GenUiOp.PatchProps("c0.title", mapOf("text" to "x"), emptyList()))))
    val next = GenUiPatchEngine.apply(skipped.snapshot, GenUiFrame(2, 3, listOf(GenUiOp.PatchProps("c0.title", mapOf("text" to "y"), emptyList()))))
    renderer.apply(store.generation + 1, next.snapshot, next.diff)
    assertEquals(2, renderer.mounts)
    assertEquals(next.snapshot.toMap(), adapter.dump())
    // Late attach: a renderer created after commits starts from the current snapshot.
    val late = RecordingAdapter()
    val lateRenderer = GenUiNativeRenderer(late)
    lateRenderer.attach(store)
    assertEquals(store.snapshot.toMap(), late.dump())
    assertSame(late.root, lateRenderer.viewOf(root))
  }

  @Test fun `reset clears mounted views, and the next snapshot mounts cleanly`() {
    val (store, renderer, adapter) = storeWithRenderer()
    val (root, nodes) = Trees.feed(cards = 1, rows = 2)
    store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes)))
    store.reset()
    assertEquals(null, adapter.root)
    assertEquals(0, renderer.viewCount)
    assertEquals(0L, store.snapshot.revision)
    store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes, target = 1)))
    assertScreenMatches(store, adapter)
  }

  @Test fun `late UI-thread delivery never rolls the screen back (QA P1-2)`() {
    val store = GenUiAstStore()
    val adapter = RecordingAdapter()
    val renderer = GenUiNativeRenderer(adapter)
    val queue = ArrayList<Runnable>()
    renderer.attach(store) { queue += it }
    val (root, nodes) = Trees.feed(cards = 1, rows = 1)
    store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes)))
    store.commit(GenUiAstCodec.encode(GenUiFrame(1, 2, listOf(GenUiOp.PatchProps("c0.title", mapOf("text" to "v2"), emptyList())))))
    store.commit(GenUiAstCodec.encode(GenUiFrame(2, 3, listOf(GenUiOp.PatchProps("c0.title", mapOf("text" to "v3"), emptyList())))))
    queue.reversed().forEach(Runnable::run)
    assertEquals(store.snapshot.toMap(), adapter.dump())
    assertEquals(3, renderer.dropped)
    assertEquals(store.generation, renderer.generation)

    // A reset overtaken by an older commit still ends empty.
    queue.clear()
    store.commit(GenUiAstCodec.encode(GenUiFrame(3, 4, listOf(GenUiOp.PatchProps("c0.title", mapOf("text" to "v4"), emptyList())))))
    store.reset()
    queue.reversed().forEach(Runnable::run)
    assertEquals(null, adapter.root)
    assertEquals(0, renderer.viewCount)
  }

  @Test fun `concurrent committers with shuffled delivery converge on the store's last snapshot`() {
    val store = GenUiAstStore()
    val adapter = RecordingAdapter()
    val renderer = GenUiNativeRenderer(adapter)
    val queue = java.util.Collections.synchronizedList(ArrayList<Runnable>())
    renderer.attach(store) { queue += it }
    val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
    val jobs = (0 until 200).map { i ->
      pool.submit {
        val (root, nodes) = Trees.feed(cards = 1 + i % 3, rows = 1 + i % 2)
        store.commit(GenUiAstCodec.encode(Trees.snapshot(root, nodes, target = 1L + i)))
        if (i % 37 == 0) store.reset()
      }
    }
    jobs.forEach { it.get() }
    pool.shutdown()
    val events = ArrayList(queue).also { it.shuffle(kotlin.random.Random(7)) }
    events.forEach(Runnable::run)
    assertEquals(store.generation, renderer.generation)
    assertEquals(store.snapshot.toMap(), adapter.dump())
  }
}

/**
 * Local Commit-lane micro-benchmark (JVM on the dev Mac; device numbers come from the probe on Pixel 9
 * per contract §4.1). 1,000 single-node PATCH_PROPS frames against a 505-node feed, each one through the
 * real path: SHA-256 check → decode → schema check → engine → snapshot swap → renderer diff apply.
 */
class GenUiCommitBenchmarkTest {
  @Test fun `1000 single-node patch commits stay under 1 ms at p50 and p95`() {
    val store = GenUiAstStore(probe = GenUiTimingProbe(capacity = 1000))
    val adapter = RecordingAdapter()
    val renderer = GenUiNativeRenderer(adapter, store.probe)
    renderer.attach(store)
    val (root, nodes) = Trees.feed(cards = 8, rows = 15)
    val snapshotBytes = GenUiAstCodec.encode(Trees.snapshot(root, nodes))
    store.commit(snapshotBytes)
    val metrics = nodes.keys.filter { it.endsWith(".m") }
    // Pre-encode so only the native side is timed; the warm-up mirrors a running app's JIT state.
    val frames = (0 until 1300).map { i ->
      GenUiAstCodec.encode(GenUiFrame(1L + i, 2L + i, listOf(GenUiOp.PatchProps(metrics[i % metrics.size], mapOf("value" to i.toLong(), "delta" to i * 0.01 - 3.0), emptyList()))))
    }
    frames.take(300).forEach { store.commit(it) }
    val bench = GenUiAstStore(probe = GenUiTimingProbe(capacity = 1000))
    val benchRenderer = GenUiNativeRenderer(RecordingAdapter(), bench.probe)
    benchRenderer.attach(bench)
    bench.commit(GenUiAstCodec.encode(store.snapshot.toSnapshotFrame(store.snapshot.revision)))
    val wall = LongArray(1000)
    for (i in 0 until 1000) {
      val t0 = System.nanoTime()
      bench.commit(frames[300 + i])
      wall[i] = System.nanoTime() - t0
    }
    wall.sort()
    val commit = bench.probe.commitStats()
    val render = bench.probe.renderStats()
    val endToEndP50 = wall[499] / 1000.0
    val endToEndP95 = wall[949] / 1000.0
    val report = JSONObject()
      .put("nodes", nodes.size).put("samples", commit.count).put("frameBytes", frames[300].size).put("snapshotBytes", snapshotBytes.size)
      .put("commitUs", JSONObject().put("p50", commit.p50Us).put("p95", commit.p95Us).put("p99", commit.p99Us).put("max", commit.maxUs))
      .put("renderUs", JSONObject().put("p50", render.p50Us).put("p95", render.p95Us).put("p99", render.p99Us).put("max", render.maxUs))
      .put("commitPlusRenderUs", JSONObject().put("p50", endToEndP50).put("p95", endToEndP95))
      .put("jvm", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"))
      .put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
    println("[genui-ast-bench] $report")
    File("build/genui-ast-bench.json").apply { parentFile?.mkdirs() }.writeText(report.toString(2))
    assertEquals(1000, commit.count)
    assertEquals(1301L, bench.snapshot.revision)
    assertTrue("commit p50 ${commit.p50Us} µs", commit.p50Us < 1000.0)
    assertTrue("commit p95 ${commit.p95Us} µs", commit.p95Us < 1000.0)
    assertTrue("commit+render p95 $endToEndP95 µs", endToEndP95 < 1000.0)
    assertEquals(1, benchRenderer.mounts)
  }
}
