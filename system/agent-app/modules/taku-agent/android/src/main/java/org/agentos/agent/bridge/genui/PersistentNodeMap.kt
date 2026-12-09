package org.agentos.agent.bridge.genui

/**
 * Immutable String-keyed hash array mapped trie (the Clojure / Scala persistent map). `get` walks at
 * most ⌈32/5⌉ = 7 levels (2 for a typical 100–1000 node card), and `put` / `remove` copy only that
 * path, so publishing a new GenUI snapshot after a one-node patch costs O(1) in the tree size while
 * every older snapshot stays valid for a renderer still reading it on another thread.
 */
internal class PersistentNodeMap<V : Any> private constructor(private val root: Any?, val size: Int) {
  private class Leaf<V>(val hash: Int, val key: String, val value: V)
  private class Collision<V>(val hash: Int, val leaves: List<Leaf<V>>)
  /** `slots` holds Leaf | Collision | Branch, ordered by bit position in `bitmap`. */
  private class Branch(val bitmap: Int, val slots: Array<Any>)

  operator fun get(key: String): V? = lookup(root, spread(key.hashCode()), key, 0)

  fun containsKey(key: String): Boolean = get(key) != null

  fun put(key: String, value: V): PersistentNodeMap<V> {
    val added = BooleanArray(1)
    val next = insert(root, spread(key.hashCode()), key, value, 0, added)
    return if (next === root) this else PersistentNodeMap(next, if (added[0]) size + 1 else size)
  }

  fun remove(key: String): PersistentNodeMap<V> {
    if (root == null) return this
    val next = delete(root, spread(key.hashCode()), key, 0)
    return if (next === root) this else PersistentNodeMap(next, size - 1)
  }

  fun forEach(action: (String, V) -> Unit) = visit(root, action)

  fun toMap(): Map<String, V> = LinkedHashMap<String, V>(size * 2).also { map -> forEach { k, v -> map[k] = v } }

  @Suppress("UNCHECKED_CAST")
  private fun lookup(node: Any?, hash: Int, key: String, shift: Int): V? = when (node) {
    null -> null
    is Leaf<*> -> if (node.key == key) node.value as V else null
    is Collision<*> -> node.leaves.firstOrNull { it.key == key }?.value as V?
    is Branch -> {
      val bit = 1 shl ((hash ushr shift) and 31)
      if (node.bitmap and bit == 0) null else lookup(node.slots[Integer.bitCount(node.bitmap and (bit - 1))], hash, key, shift + 5)
    }
    else -> error("corrupt trie")
  }

  @Suppress("UNCHECKED_CAST")
  private fun insert(node: Any?, hash: Int, key: String, value: V, shift: Int, added: BooleanArray): Any = when (node) {
    null -> Leaf(hash, key, value).also { added[0] = true }
    is Leaf<*> -> when {
      node.key == key -> if (node.value === value) node else Leaf(hash, key, value)
      node.hash == hash -> Collision(hash, listOf(node as Leaf<V>, Leaf(hash, key, value))).also { added[0] = true }
      else -> merge(node, node.hash, Leaf(hash, key, value), hash, shift).also { added[0] = true }
    }
    is Collision<*> -> if (node.hash == hash) {
      val leaves = node.leaves as List<Leaf<V>>
      val at = leaves.indexOfFirst { it.key == key }
      if (at >= 0) Collision(hash, leaves.toMutableList().also { it[at] = Leaf(hash, key, value) })
      else Collision(hash, leaves + Leaf(hash, key, value)).also { added[0] = true }
    } else merge(node, node.hash, Leaf(hash, key, value), hash, shift).also { added[0] = true }
    is Branch -> {
      val bit = 1 shl ((hash ushr shift) and 31)
      val index = Integer.bitCount(node.bitmap and (bit - 1))
      if (node.bitmap and bit == 0) {
        added[0] = true
        val slots = arrayOfNulls<Any>(node.slots.size + 1)
        System.arraycopy(node.slots, 0, slots, 0, index)
        slots[index] = Leaf(hash, key, value)
        System.arraycopy(node.slots, index, slots, index + 1, node.slots.size - index)
        Branch(node.bitmap or bit, slots.requireNoNulls())
      } else {
        val child = node.slots[index]
        val next = insert(child, hash, key, value, shift + 5, added)
        if (next === child) node else Branch(node.bitmap, node.slots.copyOf().also { it[index] = next })
      }
    }
    else -> error("corrupt trie")
  }

  /** Two entries with different hashes that collided at [shift]: they diverge by shift 30 at the latest. */
  private fun merge(a: Any, hashA: Int, b: Any, hashB: Int, shift: Int): Branch {
    val ia = (hashA ushr shift) and 31
    val ib = (hashB ushr shift) and 31
    return if (ia == ib) Branch(1 shl ia, arrayOf(merge(a, hashA, b, hashB, shift + 5)))
    else Branch((1 shl ia) or (1 shl ib), if (ia < ib) arrayOf(a, b) else arrayOf(b, a))
  }

  /** Returns the same node when [key] is absent, null when the node became empty. */
  @Suppress("UNCHECKED_CAST")
  private fun delete(node: Any, hash: Int, key: String, shift: Int): Any? = when (node) {
    is Leaf<*> -> if (node.key == key) null else node
    is Collision<*> -> {
      val leaves = node.leaves as List<Leaf<V>>
      val rest = leaves.filter { it.key != key }
      when {
        rest.size == leaves.size -> node
        rest.size == 1 -> rest[0]
        else -> Collision(node.hash, rest)
      }
    }
    is Branch -> {
      val bit = 1 shl ((hash ushr shift) and 31)
      if (node.bitmap and bit == 0) node else {
        val index = Integer.bitCount(node.bitmap and (bit - 1))
        val child = node.slots[index]
        val next = delete(child, hash, key, shift + 5)
        when {
          next === child -> node
          next == null && node.slots.size == 1 -> null
          next == null && node.slots.size == 2 && node.slots[1 - index] !is Branch -> node.slots[1 - index]
          next == null -> Branch(node.bitmap and bit.inv(), Array(node.slots.size - 1) { if (it < index) node.slots[it] else node.slots[it + 1] })
          // A lone leaf can move up: lookups compare keys at leaves, and every key routed here shares its prefix.
          node.slots.size == 1 && next !is Branch -> next
          else -> Branch(node.bitmap, node.slots.copyOf().also { it[index] = next })
        }
      }
    }
    else -> error("corrupt trie")
  }

  @Suppress("UNCHECKED_CAST")
  private fun visit(node: Any?, action: (String, V) -> Unit) {
    when (node) {
      null -> Unit
      is Leaf<*> -> action(node.key, node.value as V)
      is Collision<*> -> node.leaves.forEach { action(it.key, it.value as V) }
      is Branch -> node.slots.forEach { visit(it, action) }
    }
  }

  companion object {
    private val EMPTY = PersistentNodeMap<Any>(null, 0)

    @Suppress("UNCHECKED_CAST")
    fun <V : Any> empty(): PersistentNodeMap<V> = EMPTY as PersistentNodeMap<V>

    private fun spread(h: Int): Int = h xor (h ushr 16)
  }
}
