package org.agentos.agent.bridge.genui

/**
 * Platform half of the renderer: creates, patches and arranges concrete views. The Android
 * implementation is [AndroidGenUiViewAdapter]; JVM tests use a recording fake to prove that a
 * one-prop patch touches exactly one view.
 */
interface GenUiViewAdapter<V : Any> {
  /** New view for [node] with every prop bound; children are attached later through [setChildren]. */
  fun create(id: String, node: GenUiNode): V
  /** Re-binds only the keys in [change]; [node] is the node after the patch. */
  fun patch(view: V, node: GenUiNode, change: PropsChange)
  /** Makes [children] the exact ordered child list of [parent], moving as few views as possible. */
  fun setChildren(parent: V, node: GenUiNode, children: List<V>)
  /** Detaches [view] from its parent; it will not be used again. */
  fun discard(view: V)
  /** Shows [view] (or nothing) as the surface root. */
  fun mountRoot(view: V?)
}

/**
 * Applies [PatchDiff]s straight to native views, keyed by `nodeId` (O(1) per change), without the JS
 * thread or a React reconciliation pass. Must be called on the thread that owns the views (the UI
 * thread on Android). A diff whose base revision is not the one on screen (missed frame, store reset,
 * late attach) re-mounts from that diff's own immutable snapshot, so the screen can never drift.
 */
class GenUiNativeRenderer<V : Any>(
  private val adapter: GenUiViewAdapter<V>,
  private val probe: GenUiTimingProbe? = null,
  private val clock: () -> Long = System::nanoTime,
) {
  private val views = HashMap<String, V>()

  /** Revision currently on screen; -1 before the first mount. */
  var revision: Long = -1
    private set
  var mounts: Int = 0
    private set
  val viewCount: Int get() = views.size
  fun viewOf(id: String): V? = views[id]

  fun apply(snapshot: GenUiSnapshot, diff: PatchDiff) {
    if (diff.baseRevision != revision) return mount(snapshot)
    val start = clock()
    for (id in diff.removed) views.remove(id)?.let(adapter::discard)
    for (id in diff.replaced) views.remove(id)?.let(adapter::discard)
    for (id in diff.created) views[id] = adapter.create(id, snapshot[id] ?: continue)
    for (id in diff.replaced) views[id] = adapter.create(id, snapshot[id] ?: continue)
    for (change in diff.props) {
      val view = views[change.id] ?: continue
      adapter.patch(view, snapshot[change.id] ?: continue, change)
    }
    val resync = LinkedHashSet<String>()
    diff.childrenChanged.mapTo(resync) { it.id }
    for (id in diff.created) if (snapshot[id]?.children?.isNotEmpty() == true) resync += id
    for (id in diff.replaced) {
      if (snapshot[id]?.children?.isNotEmpty() == true) resync += id
      snapshot.parentOf(id)?.let { resync += it }
    }
    for (id in resync) sync(snapshot, id)
    if (diff.rootChanged) adapter.mountRoot(diff.rootId?.let { views[it] })
    revision = diff.revision
    probe?.recordRender(clock() - start)
  }

  /** Full mount of [snapshot]: only on first attach or after a missed frame. */
  fun mount(snapshot: GenUiSnapshot) {
    val start = clock()
    for (view in views.values) adapter.discard(view)
    views.clear()
    val root = snapshot.rootId
    if (root != null && snapshot[root] != null) {
      val order = ArrayList<String>()
      val stack = ArrayDeque<String>().apply { addLast(root) }
      while (stack.isNotEmpty()) {
        val id = stack.removeLast()
        val node = snapshot[id] ?: continue
        order += id
        views[id] = adapter.create(id, node)
        for (i in node.children.indices.reversed()) stack.addLast(node.children[i])
      }
      for (id in order) if (snapshot[id]!!.children.isNotEmpty()) sync(snapshot, id)
    }
    adapter.mountRoot(root?.let { views[it] })
    revision = snapshot.revision
    mounts++
    probe?.recordRender(clock() - start)
  }

  private fun sync(snapshot: GenUiSnapshot, id: String) {
    val node = snapshot[id] ?: return
    val view = views[id] ?: return
    adapter.setChildren(view, node, node.children.mapNotNull { views[it] })
  }
}
