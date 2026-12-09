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
 * thread on Android). Events carry the store generation: stale ones are dropped, and a diff that is
 * not the immediate successor of what is on screen (missed frame, reordering, late attach) re-mounts
 * from its own immutable snapshot, so the screen can neither drift nor roll back.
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
  /** Store generation currently on screen; events at or below it are stale and dropped. */
  var generation: Long = -1
    private set
  var dropped: Int = 0
    private set
  var mounts: Int = 0
    private set
  val viewCount: Int get() = views.size
  fun viewOf(id: String): V? = views[id]

  /**
   * Applies one commit event. An event whose [generation] is not newer than the screen arrived late
   * (thread hop, racing commits) and is dropped, so an old snapshot can never overwrite a newer one.
   */
  fun apply(generation: Long, snapshot: GenUiSnapshot, diff: PatchDiff) {
    if (generation <= this.generation) { dropped++; return }
    // A diff is only valid against the exact tree it was computed from: the previous generation.
    // Revisions alone are not enough (they restart after a reset), so anything else re-mounts.
    if (generation != this.generation + 1 || diff.baseRevision != revision) return mount(generation, snapshot)
    this.generation = generation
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

  /** Store reset: removes every mounted view. */
  fun clear(generation: Long) {
    if (generation <= this.generation) { dropped++; return }
    this.generation = generation
    for (view in views.values) adapter.discard(view)
    views.clear()
    adapter.mountRoot(null)
    revision = GenUiSnapshot.EMPTY.revision
  }

  /** Full mount of [snapshot] at store [generation]: only on first attach or after a missed frame. */
  fun mount(generation: Long, snapshot: GenUiSnapshot) {
    if (generation < this.generation) { dropped++; return }
    this.generation = generation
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

  /** Mounts the store's current state and returns a listener that feeds this renderer via [post]. */
  fun attach(store: GenUiAstStore, post: (Runnable) -> Unit = Runnable::run): GenUiAstStore.Listener {
    val listener = object : GenUiAstStore.Listener {
      override fun onCommit(generation: Long, snapshot: GenUiSnapshot, diff: PatchDiff) = post(Runnable { apply(generation, snapshot, diff) })
      override fun onReset(generation: Long) = post(Runnable { clear(generation) })
    }
    val state = store.subscribe(listener)
    post(Runnable { mount(state.generation, state.snapshot) })
    return listener
  }

  private fun sync(snapshot: GenUiSnapshot, id: String) {
    val node = snapshot[id] ?: return
    val view = views[id] ?: return
    adapter.setChildren(view, node, node.children.mapNotNull { views[it] })
  }
}
