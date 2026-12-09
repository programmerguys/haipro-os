package org.agentos.agent.bridge.genui

/**
 * L1 GenUI AST protocol `haipro.genui-ast/1`, the Kotlin half of the contract whose TypeScript half is
 * `src/genui/genuiAstProtocol.ts`. Wire spec: `docs/genui-ast.md`. The cross-language fixture
 * (`src/test/resources/genui/cases.json`, produced by the TS compiler) pins both sides to the same bytes.
 *
 * Values are plain Kotlin: `null`, [Boolean], [Long] (integers within ±(2^53−1)), [Double] (everything
 * else, always finite), [String], `List<Any?>` and `Map<String, Any?>`. Decoding and JSON parsing
 * normalise numbers the same way, so `==` on nodes is semantic equality.
 */
object GenUiLimits {
  const val MAX_FRAME_BYTES = 256 * 1024
  const val MAX_DEPTH = 32
  const val MAX_NODES = 4096
  const val MAX_CHILDREN = 1024
  const val MAX_OPS = 16384
  const val MAX_STRINGS = 65535
  const val MAX_STRING_BYTES = 16 * 1024
  const val MAX_PROPS = 64
  const val MAX_REVISION = 0xffffffffL
  const val MAX_SAFE_INTEGER = 9007199254740991L
  internal const val MAX_NESTED_KEY = 256
  internal const val MAX_PROP_STRING = 4096
}

/** Primitive pool. The wire tag is `ordinal + 1`; never reorder, only append with a protocol bump. */
enum class GenUiType(val container: Boolean) {
  Box(true), Row(true), Column(true), Text(false), Metric(false), Progress(false), Badge(false), Button(false), List(true), Divider(false);

  val tag: Int get() = ordinal + 1

  companion object {
    private val byName = entries.associateBy { it.name }
    fun fromTag(tag: Int): GenUiType = entries.getOrNull(tag - 1) ?: throw GenUiAstRejected("BAD_TYPE", "type tag $tag")
    fun fromName(name: String?): GenUiType = byName[name] ?: throw GenUiAstRejected("BAD_TYPE", name.toString())
  }
}

/** Why a frame was refused. Codes are the same strings as the TS `GenUiRejectCode`. */
class GenUiAstRejected(val code: String, detail: String) : Exception("$code: $detail")

data class GenUiNode(val type: GenUiType, val props: Map<String, Any?>, val children: List<String>)

sealed class GenUiOp {
  abstract val id: String
  data class SetRoot(override val id: String) : GenUiOp()
  data class Upsert(override val id: String, val type: GenUiType, val props: Map<String, Any?>, val children: List<String>) : GenUiOp()
  data class PatchProps(override val id: String, val set: Map<String, Any?>, val unset: List<String>) : GenUiOp()
  data class Remove(override val id: String) : GenUiOp()
  data class Reorder(override val id: String, val children: List<String>) : GenUiOp()

  val wireName: String get() = when (this) {
    is SetRoot -> "SET_ROOT"
    is Upsert -> "UPSERT_NODE"
    is PatchProps -> "PATCH_PROPS"
    is Remove -> "REMOVE_NODE"
    is Reorder -> "REORDER_CHILDREN"
  }
}

data class GenUiFrame(val base: Long, val target: Long, val ops: List<GenUiOp>) {
  /** A frame whose first op is SET_ROOT replaces the whole tree and ignores [base]. */
  val isSnapshot: Boolean get() = ops.firstOrNull() is GenUiOp.SetRoot
}

/**
 * Per-primitive prop schema, identical to `PROP_SCHEMA` in genuiAstProtocol.ts. `style` (design tokens)
 * and `on` (declarative action bindings, never code) are accepted on every primitive; anything else
 * outside the list is refused.
 */
object GenUiSchema {
  private enum class Kind { STRING, TEXT, NUMBER, INT, UNIT, BOOLEAN }

  private val NODE_ID = Regex("[A-Za-z0-9_.:-]{1,64}")
  private val PROP_KEY = Regex("[A-Za-z][A-Za-z0-9_]{0,31}")
  private val ACTION_NAME = Regex("[a-z][a-z0-9_.-]{0,63}")
  private val EVENTS = setOf("press", "longPress")
  private val COMMON = mapOf("testId" to Kind.STRING)
  private val PROPS: Map<GenUiType, Map<String, Kind>> = mapOf(
    GenUiType.Box to emptyMap(),
    GenUiType.Row to mapOf("gap" to Kind.NUMBER, "align" to Kind.STRING, "justify" to Kind.STRING, "wrap" to Kind.BOOLEAN),
    GenUiType.Column to mapOf("gap" to Kind.NUMBER, "align" to Kind.STRING, "justify" to Kind.STRING),
    GenUiType.Text to mapOf("text" to Kind.STRING, "variant" to Kind.STRING, "tone" to Kind.STRING, "maxLines" to Kind.INT),
    GenUiType.Metric to mapOf("label" to Kind.STRING, "value" to Kind.TEXT, "unit" to Kind.STRING, "delta" to Kind.TEXT, "tone" to Kind.STRING),
    GenUiType.Progress to mapOf("value" to Kind.UNIT, "label" to Kind.STRING, "tone" to Kind.STRING),
    GenUiType.Badge to mapOf("text" to Kind.STRING, "tone" to Kind.STRING),
    GenUiType.Button to mapOf("label" to Kind.STRING, "variant" to Kind.STRING, "disabled" to Kind.BOOLEAN),
    GenUiType.List to mapOf("gap" to Kind.NUMBER, "ordered" to Kind.BOOLEAN),
    GenUiType.Divider to mapOf("inset" to Kind.NUMBER),
  )

  fun isNodeId(id: String): Boolean = NODE_ID.matches(id)

  fun checkNodeId(id: String): String = if (NODE_ID.matches(id)) id else throw GenUiAstRejected("BAD_ID", id)

  fun checkProps(type: GenUiType, props: Map<String, Any?>) {
    if (props.size > GenUiLimits.MAX_PROPS) throw GenUiAstRejected("LIMIT", "too many props")
    for ((key, value) in props) {
      if (!PROP_KEY.matches(key)) throw GenUiAstRejected("BAD_PROP", key)
      when (key) {
        "style" -> checkStyle(value)
        "on" -> checkActions(value)
        else -> checkValue(type, key, value)
      }
    }
  }

  private fun checkValue(type: GenUiType, key: String, value: Any?) {
    val kind = PROPS.getValue(type)[key] ?: COMMON[key] ?: throw GenUiAstRejected("UNKNOWN_PROP", "${type.name}.$key")
    if (value == null) return
    val ok = when (kind) {
      Kind.STRING -> value is String && value.length <= GenUiLimits.MAX_PROP_STRING
      Kind.TEXT -> (value is String && value.length <= GenUiLimits.MAX_PROP_STRING) || value is Long || value is Double
      Kind.NUMBER -> value is Long || value is Double
      Kind.INT -> value is Long && value in 0..1000
      Kind.UNIT -> (value is Long && value in 0..1) || (value is Double && value >= 0.0 && value <= 1.0)
      Kind.BOOLEAN -> value is Boolean
    }
    if (!ok) throw GenUiAstRejected("BAD_PROP", "${type.name}.$key")
  }

  private fun checkStyle(value: Any?) {
    if (value == null) return
    val map = value as? Map<*, *> ?: throw GenUiAstRejected("BAD_PROP", "style must be a map")
    if (map.size > GenUiLimits.MAX_PROPS) throw GenUiAstRejected("LIMIT", "style keys")
    for ((key, token) in map) {
      if (key !is String || !PROP_KEY.matches(key)) throw GenUiAstRejected("BAD_PROP", "style.$key")
      val ok = (token is String && token.length <= 64) || token is Long || token is Double || token is Boolean
      if (!ok) throw GenUiAstRejected("BAD_PROP", "style.$key")
    }
  }

  private fun checkActions(value: Any?) {
    if (value == null) return
    val map = value as? Map<*, *> ?: throw GenUiAstRejected("BAD_ACTION", "on must be a map")
    for ((event, binding) in map) {
      if (event !is String || event !in EVENTS) throw GenUiAstRejected("BAD_ACTION", "event $event")
      @Suppress("UNCHECKED_CAST")
      val entry = binding as? Map<Any?, Any?> ?: throw GenUiAstRejected("BAD_ACTION", "$event binding")
      for (key in entry.keys) if (key != "action" && key != "params") throw GenUiAstRejected("BAD_ACTION", "$event.$key")
      val action = entry["action"]
      if (action !is String || !ACTION_NAME.matches(action)) throw GenUiAstRejected("BAD_ACTION", "$event.action")
      val params = entry["params"]
      if (params != null && params !is Map<*, *>) throw GenUiAstRejected("BAD_ACTION", "$event.params")
    }
  }
}

/** Declarative action fired by a rendered node (`on.press` / `on.longPress`); the host decides what it means. */
data class GenUiAction(val nodeId: String, val event: String, val action: String, val params: Map<String, Any?>)
