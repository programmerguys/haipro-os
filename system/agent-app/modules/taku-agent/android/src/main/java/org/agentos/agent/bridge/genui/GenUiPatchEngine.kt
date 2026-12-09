package org.agentos.agent.bridge.genui

/**
 * Immutable GenUI tree at one revision. Nodes and the child → parent index live in persistent maps, so
 * lookups are O(1) and a new snapshot shares everything a patch did not touch with the previous one;
 * a renderer can keep reading an older snapshot on the UI thread while the next frame commits.
 */
class GenUiSnapshot internal constructor(
  val revision: Long,
  val rootId: String?,
  internal val nodes: PersistentNodeMap<GenUiNode>,
  internal val parents: PersistentNodeMap<String>,
) {
  val size: Int get() = nodes.size
  operator fun get(id: String): GenUiNode? = nodes[id]
  fun parentOf(id: String): String? = parents[id]
  /** O(n) copy for debugging, tests and full re-mounts. */
  fun toMap(): Map<String, GenUiNode> = nodes.toMap()

  /**
   * The canonical snapshot frame of this tree (SET_ROOT + every reachable node in pre-order), the same
   * op order as `snapshotOps` in genuiAstCompiler.ts, so both sides encode identical bytes.
   */
  fun toSnapshotFrame(target: Long = maxOf(revision, 1)): GenUiFrame {
    val root = rootId ?: return GenUiFrame(0, target, emptyList())
    val ops = ArrayList<GenUiOp>(size + 1).apply { add(GenUiOp.SetRoot(root)) }
    val seen = HashSet<String>()
    val stack = ArrayDeque<String>().apply { addLast(root) }
    while (stack.isNotEmpty()) {
      val id = stack.removeLast()
      val node = nodes[id] ?: continue
      if (!seen.add(id)) continue
      ops += GenUiOp.Upsert(id, node.type, node.props, node.children)
      for (i in node.children.indices.reversed()) stack.addLast(node.children[i])
    }
    return GenUiFrame(0, target, ops)
  }

  companion object {
    val EMPTY = GenUiSnapshot(0, null, PersistentNodeMap.empty(), PersistentNodeMap.empty())
  }
}

data class PropsChange(val id: String, val set: Map<String, Any?>, val unset: List<String>)
data class ChildrenChange(val id: String, val children: List<String>)

/**
 * Minimal change set of one frame, computed per touched node (old vs new), so ops that cancel out or
 * repeat collapse. A renderer applies it in field order: [removed], [created], [replaced], [props],
 * then re-syncs child lists of [childrenChanged] (which already includes parents of created/replaced
 * nodes whose list changed) and finally re-points the root when [rootChanged].
 */
data class PatchDiff(
  /** Revision of the snapshot this diff applies to; a renderer at any other revision re-mounts instead. */
  val baseRevision: Long,
  val revision: Long,
  val rootId: String?,
  val rootChanged: Boolean,
  val removed: List<String>,
  val created: List<String>,
  val replaced: List<String>,
  val props: List<PropsChange>,
  val childrenChanged: List<ChildrenChange>,
) {
  val isEmpty: Boolean get() = !rootChanged && removed.isEmpty() && created.isEmpty() && replaced.isEmpty() && props.isEmpty() && childrenChanged.isEmpty()
  val changeCount: Int get() = removed.size + created.size + replaced.size + props.size + childrenChanged.size + (if (rootChanged) 1 else 0)
}

class GenUiPatchResult(val snapshot: GenUiSnapshot, val diff: PatchDiff)

/**
 * Applies decoded `haipro.genui-ast/1` frames to a [GenUiSnapshot]; same rules as `applyFrame` in
 * genuiAstPatch.ts. A frame is atomic: ops run on persistent working maps, then only what the frame
 * touched is validated (children exist, single parent, containers only, no orphans, no cycles, depth
 * ≤ 32 by walking at most 32 parents). Any violation throws [GenUiAstRejected] and the input snapshot
 * stays current. Cost is proportional to the frame, not to the tree.
 */
object GenUiPatchEngine {
  fun apply(current: GenUiSnapshot, frame: GenUiFrame): GenUiPatchResult {
    val snapshot = frame.isSnapshot
    if (!snapshot && frame.base != current.revision) throw GenUiAstRejected("STALE_BASE", "frame base ${frame.base} != revision ${current.revision}")
    if (!snapshot && frame.target <= current.revision) throw GenUiAstRejected("BAD_REVISION", "target does not advance")
    val tx = Transaction(current)
    frame.ops.forEachIndexed { index, op -> tx.run(op, index) }
    tx.validate()
    val next = GenUiSnapshot(frame.target, tx.root, tx.nodes, tx.parents)
    return GenUiPatchResult(next, diff(current, next, tx.touched))
  }

  private class Transaction(val before: GenUiSnapshot) {
    var root: String? = before.rootId
    var nodes = before.nodes
    var parents = before.parents
    /** Insertion-ordered: the diff lists changes in the order the frame made them. */
    val touched = LinkedHashSet<String>()
    val structural = LinkedHashSet<String>()
    val attached = LinkedHashSet<String>()
    val detached = LinkedHashSet<String>()

    fun run(op: GenUiOp, index: Int) {
      touched += op.id
      when (op) {
        is GenUiOp.SetRoot -> {
          if (index != 0) throw GenUiAstRejected("BAD_OP", "SET_ROOT must be the first op")
          before.nodes.forEach { id, _ -> touched += id }
          nodes = PersistentNodeMap.empty()
          parents = PersistentNodeMap.empty()
          root = op.id
        }
        is GenUiOp.Upsert -> {
          GenUiSchema.checkProps(op.type, op.props)
          val old = nodes[op.id]
          if (old == null && op.id != root && !parents.containsKey(op.id)) detached += op.id
          setChildren(op.id, old?.children ?: emptyList(), op.children)
          nodes = nodes.put(op.id, GenUiNode(op.type, op.props, op.children))
        }
        is GenUiOp.PatchProps -> {
          val old = nodes[op.id] ?: throw GenUiAstRejected("MISSING_NODE", op.id)
          val props = LinkedHashMap(old.props)
          props.putAll(op.set)
          for (key in op.unset) props.remove(key)
          GenUiSchema.checkProps(old.type, op.set)
          if (props.size > GenUiLimits.MAX_PROPS) throw GenUiAstRejected("LIMIT", "too many props")
          nodes = nodes.put(op.id, old.copy(props = props))
        }
        is GenUiOp.Reorder -> {
          val old = nodes[op.id] ?: throw GenUiAstRejected("MISSING_NODE", op.id)
          setChildren(op.id, old.children, op.children)
          nodes = nodes.put(op.id, old.copy(children = op.children))
        }
        is GenUiOp.Remove -> {
          if (nodes[op.id] == null) throw GenUiAstRejected("MISSING_NODE", op.id)
          if (op.id == root) throw GenUiAstRejected("REMOVE_ROOT", op.id)
          parents[op.id]?.let { parent ->
            nodes[parent]?.let { owner -> nodes = nodes.put(parent, owner.copy(children = owner.children.filter { it != op.id })) }
            parents = parents.remove(op.id)
            touched += parent
          }
          val stack = ArrayDeque<String>().apply { addLast(op.id) }
          while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            val node = nodes[id] ?: continue
            nodes = nodes.remove(id)
            touched += id
            detached -= id; structural -= id; attached -= id
            for (child in node.children) if (parents[child] == id) { parents = parents.remove(child); stack.addLast(child) }
          }
        }
      }
    }

    private fun setChildren(id: String, before: List<String>, after: List<String>) {
      if (after.size > GenUiLimits.MAX_CHILDREN) throw GenUiAstRejected("LIMIT", "too many children")
      val next = HashSet<String>(after.size * 2)
      for (child in after) if (!next.add(child)) throw GenUiAstRejected("DUPLICATE_CHILD", id)
      // A child dropped again in the same frame is no longer "newly attached": its depth check would
      // otherwise look up a parent it no longer has.
      for (child in before) if (child !in next && parents[child] == id) { parents = parents.remove(child); attached -= child; detached += child }
      for (child in after) {
        val owner = parents[child]
        when {
          owner == null -> { parents = parents.put(child, id); attached += child; detached -= child }
          owner != id -> throw GenUiAstRejected("MULTI_PARENT", "$child already belongs to $owner")
        }
      }
      structural += id
    }

    fun validate() {
      val rootId = root
      if (rootId == null || nodes[rootId] == null) throw GenUiAstRejected("NO_ROOT", rootId.toString())
      if (parents.containsKey(rootId)) throw GenUiAstRejected("CYCLE", "root has a parent")
      if (nodes.size > GenUiLimits.MAX_NODES) throw GenUiAstRejected("LIMIT", "too many nodes")
      for (id in structural) {
        val node = nodes[id] ?: continue
        if (node.children.isNotEmpty() && !node.type.container) throw GenUiAstRejected("LEAF_CHILDREN", id)
        for (child in node.children) if (nodes[child] == null) throw GenUiAstRejected("MISSING_CHILD", "$id -> $child")
      }
      for (id in detached) if (nodes[id] != null && id != rootId && !parents.containsKey(id)) throw GenUiAstRejected("ORPHAN", id)
      for (id in attached) {
        if (nodes[id] == null) continue
        val parent = parents[id] ?: throw GenUiAstRejected("ORPHAN", id)
        val budget = GenUiLimits.MAX_DEPTH - depthOf(parent, rootId)
        if (height(id, budget) > budget) throw GenUiAstRejected("TOO_DEEP", id)
      }
      for (id in structural) if (nodes[id] != null) depthOf(id, rootId)
    }

    /** Walks up at most MAX_DEPTH parents: catches cycles, detached islands and over-deep nodes in O(1). */
    private fun depthOf(id: String, rootId: String): Int {
      val path = ArrayList<String>(8).apply { add(id) }
      var at = id
      while (at != rootId) {
        val up = parents[at] ?: throw GenUiAstRejected("ORPHAN", at)
        if (up in path) throw GenUiAstRejected("CYCLE", id)
        path += up
        if (path.size > GenUiLimits.MAX_DEPTH) throw GenUiAstRejected("TOO_DEEP", id)
        at = up
      }
      return path.size
    }

    /** Height of the subtree at [id] (leaf = 1), giving up once it passes [budget] (which also ends cycles). */
    private fun height(id: String, budget: Int): Int {
      if (budget <= 0) return 1
      var best = 0
      for (child in nodes[id]?.children ?: emptyList()) {
        best = maxOf(best, height(child, budget - 1))
        if (best >= budget) break
      }
      return best + 1
    }
  }

  private fun diff(before: GenUiSnapshot, after: GenUiSnapshot, touched: Set<String>): PatchDiff {
    val removed = ArrayList<String>()
    val created = ArrayList<String>()
    val replaced = ArrayList<String>()
    val props = ArrayList<PropsChange>()
    val children = ArrayList<ChildrenChange>()
    for (id in touched) {
      val old = before.nodes[id]
      val new = after.nodes[id]
      when {
        old == null && new == null -> Unit
        old == null -> created += id
        new == null -> removed += id
        old.type != new.type -> replaced += id
        else -> {
          if (old.props != new.props) {
            val set = LinkedHashMap<String, Any?>()
            for ((key, value) in new.props) if (!old.props.containsKey(key) || old.props[key] != value) set[key] = value
            val unset = old.props.keys.filter { !new.props.containsKey(it) }
            if (set.isNotEmpty() || unset.isNotEmpty()) props += PropsChange(id, set, unset)
          }
          if (old.children != new.children) children += ChildrenChange(id, new.children)
        }
      }
    }
    return PatchDiff(before.revision, after.revision, after.rootId, before.rootId != after.rootId || (before.rootId != null && before.rootId in replaced), removed, created, replaced, props, children)
  }
}
