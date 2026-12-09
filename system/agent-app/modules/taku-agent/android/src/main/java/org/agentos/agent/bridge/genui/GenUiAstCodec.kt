package org.agentos.agent.bridge.genui

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Ed25519 trailer of a frame: the 8-byte key id, the signature, and the byte range it covers. */
class GenUiFrameSignature(val keyId: ByteArray, val signature: ByteArray, val signedLength: Int)

class DecodedGenUiFrame(val frame: GenUiFrame, val hasSha: Boolean, val signature: GenUiFrameSignature?)

/**
 * Binary codec for `haipro.genui-ast/1` (spec: docs/genui-ast.md). Mirrors `genuiAstCodec.ts`: strings
 * interned in first-use order, map keys sorted by UTF-16 code units, minimal varints, integers within
 * ±(2^53−1) as varints and other numbers as float64. The decoder refuses non-canonical input, checks
 * every read against the frame end, and bounds depth, counts and sizes before allocating.
 */
object GenUiAstCodec {
  const val SCHEMA = "haipro.genui-ast/1"
  const val TREE_SCHEMA = "haipro.genui-ast-tree/1"
  const val SHA_BYTES = 32
  const val KEY_ID_BYTES = 8
  const val SIGNATURE_BYTES = 64
  private const val MAGIC_0 = 0x48
  private const val MAGIC_1 = 0x47
  private const val VERSION = 1
  private const val FLAG_SHA = 1
  private const val FLAG_SIG = 2

  private const val OP_SET_ROOT = 1
  private const val OP_UPSERT = 2
  private const val OP_PATCH = 3
  private const val OP_REMOVE = 4
  private const val OP_REORDER = 5

  private const val V_NULL = 0
  private const val V_FALSE = 1
  private const val V_TRUE = 2
  private const val V_UINT = 3
  private const val V_NINT = 4
  private const val V_F64 = 5
  private const val V_STRING = 6
  private const val V_LIST = 7
  private const val V_MAP = 8

  /** Detached signer (tests and the Mac publisher): returns 8-byte key id + 64-byte Ed25519 signature. */
  fun interface Signer { fun sign(signed: ByteArray): Pair<ByteArray, ByteArray> }

  // ---- encode -----------------------------------------------------------------------------------------

  private class Writer(capacity: Int = 256) {
    var bytes = ByteArray(capacity)
    var length = 0
    private fun ensure(extra: Int) {
      if (length + extra <= bytes.size) return
      var size = bytes.size * 2
      while (size < length + extra) size *= 2
      bytes = bytes.copyOf(size)
    }
    fun byte(value: Int) { ensure(1); bytes[length++] = value.toByte() }
    fun raw(data: ByteArray, from: Int = 0, to: Int = data.size) { ensure(to - from); System.arraycopy(data, from, bytes, length, to - from); length += to - from }
    fun varuint(value: Long) {
      ensure(10)
      var v = value
      while (v >= 0x80) { bytes[length++] = ((v and 0x7f) or 0x80).toByte(); v = v ushr 7 }
      bytes[length++] = v.toByte()
    }
    fun f64(value: Double) {
      ensure(8)
      var bits = java.lang.Double.doubleToRawLongBits(value)
      repeat(8) { bytes[length++] = (bits and 0xff).toByte(); bits = bits ushr 8 }
    }
    fun toByteArray(): ByteArray = bytes.copyOf(length)
  }

  private class StringPool {
    val index = HashMap<String, Int>()
    val encoded = ArrayList<ByteArray>()
    fun ref(text: String): Long {
      index[text]?.let { return it.toLong() }
      val bytes = utf8Encode(text)
      if (bytes.size > GenUiLimits.MAX_STRING_BYTES) throw GenUiAstRejected("LIMIT", "string too long")
      if (encoded.size >= GenUiLimits.MAX_STRINGS) throw GenUiAstRejected("LIMIT", "too many strings")
      index[text] = encoded.size
      encoded += bytes
      return (encoded.size - 1).toLong()
    }
  }

  private fun writeValue(out: Writer, pool: StringPool, value: Any?, depth: Int) {
    if (depth > GenUiLimits.MAX_DEPTH) throw GenUiAstRejected("TOO_DEEP", "value nesting")
    when (val v = normalizeNumber(value)) {
      null -> out.byte(V_NULL)
      false -> out.byte(V_FALSE)
      true -> out.byte(V_TRUE)
      is Long -> if (v >= 0) { out.byte(V_UINT); out.varuint(v) } else { out.byte(V_NINT); out.varuint(-1 - v) }
      is Double -> { out.byte(V_F64); out.f64(v) }
      is String -> { out.byte(V_STRING); out.varuint(pool.ref(v)) }
      is List<*> -> {
        if (v.size > GenUiLimits.MAX_CHILDREN) throw GenUiAstRejected("LIMIT", "list too long")
        out.byte(V_LIST); out.varuint(v.size.toLong())
        for (item in v) writeValue(out, pool, item, depth + 1)
      }
      is Map<*, *> -> {
        if (v.size > GenUiLimits.MAX_PROPS) throw GenUiAstRejected("LIMIT", "map too large")
        out.byte(V_MAP); out.varuint(v.size.toLong())
        @Suppress("UNCHECKED_CAST") val map = v as Map<Any?, Any?>
        for (key in sortedKeys(map)) {
          if (key.length > GenUiLimits.MAX_NESTED_KEY) throw GenUiAstRejected("BAD_VALUE", "map key too long")
          out.varuint(pool.ref(key))
          writeValue(out, pool, map[key], depth + 1)
        }
      }
      else -> throw GenUiAstRejected("BAD_VALUE", v.javaClass.simpleName)
    }
  }

  private fun writeProps(out: Writer, pool: StringPool, props: Map<String, Any?>) {
    out.varuint(props.size.toLong())
    for (key in props.keys.sorted()) { out.varuint(pool.ref(key)); writeValue(out, pool, props[key], 1) }
  }

  private fun writeIds(out: Writer, pool: StringPool, ids: List<String>) {
    if (ids.size > GenUiLimits.MAX_CHILDREN) throw GenUiAstRejected("LIMIT", "too many children")
    out.varuint(ids.size.toLong())
    for (id in ids) out.varuint(pool.ref(GenUiSchema.checkNodeId(id)))
  }

  private fun checkOp(op: GenUiOp) {
    GenUiSchema.checkNodeId(op.id)
    when (op) {
      is GenUiOp.Upsert -> GenUiSchema.checkProps(op.type, op.props)
      is GenUiOp.PatchProps -> {
        for (key in op.unset) if (key in op.set) throw GenUiAstRejected("NONCANONICAL", "prop $key both set and unset")
        if (op.unset.toSet().size != op.unset.size) throw GenUiAstRejected("NONCANONICAL", "duplicate unset")
      }
      else -> Unit
    }
  }

  fun encode(frame: GenUiFrame, sha256: Boolean = true, signer: Signer? = null): ByteArray {
    if (frame.base !in 0..GenUiLimits.MAX_REVISION) throw GenUiAstRejected("BAD_REVISION", "base")
    if (frame.target !in 0..GenUiLimits.MAX_REVISION) throw GenUiAstRejected("BAD_REVISION", "target")
    if (frame.target <= frame.base) throw GenUiAstRejected("BAD_REVISION", "target must be greater than base")
    if (frame.ops.size > GenUiLimits.MAX_OPS) throw GenUiAstRejected("LIMIT", "too many ops")
    val pool = StringPool()
    val body = Writer()
    body.varuint(frame.ops.size.toLong())
    for (op in frame.ops) {
      checkOp(op)
      val id = pool.ref(op.id)
      when (op) {
        is GenUiOp.SetRoot -> { body.byte(OP_SET_ROOT); body.varuint(id) }
        is GenUiOp.Remove -> { body.byte(OP_REMOVE); body.varuint(id) }
        is GenUiOp.Upsert -> {
          body.byte(OP_UPSERT); body.varuint(id); body.byte(op.type.tag)
          writeProps(body, pool, op.props)
          writeIds(body, pool, op.children)
        }
        is GenUiOp.PatchProps -> {
          body.byte(OP_PATCH); body.varuint(id)
          writeProps(body, pool, op.set)
          val unset = op.unset.sorted()
          body.varuint(unset.size.toLong())
          for (key in unset) body.varuint(pool.ref(key))
        }
        is GenUiOp.Reorder -> { body.byte(OP_REORDER); body.varuint(id); writeIds(body, pool, op.children) }
      }
    }
    val out = Writer(body.length + 64)
    out.byte(MAGIC_0); out.byte(MAGIC_1); out.byte(VERSION)
    out.byte((if (sha256) FLAG_SHA else 0) or (if (signer != null) FLAG_SIG else 0))
    out.varuint(frame.base); out.varuint(frame.target)
    out.varuint(pool.encoded.size.toLong())
    for (text in pool.encoded) { out.varuint(text.size.toLong()); out.raw(text) }
    out.raw(body.bytes, 0, body.length)
    if (sha256) out.raw(sha256(out.bytes, out.length))
    if (signer != null) {
      val (keyId, signature) = signer.sign(out.toByteArray())
      if (keyId.size != KEY_ID_BYTES || signature.size != SIGNATURE_BYTES) throw GenUiAstRejected("BAD_SIGNATURE", "signer output size")
      out.raw(keyId); out.raw(signature)
    }
    if (out.length > GenUiLimits.MAX_FRAME_BYTES) throw GenUiAstRejected("TOO_LARGE", "${out.length} bytes")
    return out.toByteArray()
  }

  // ---- decode -----------------------------------------------------------------------------------------

  private class Reader(val bytes: ByteArray, var pos: Int, val end: Int) {
    fun byte(): Int {
      if (pos >= end) throw GenUiAstRejected("TRUNCATED", "unexpected end of frame")
      return bytes[pos++].toInt() and 0xff
    }
    /** Minimal LEB128, at most 8 bytes (enough for 2^53), bounded by [max]. */
    fun varuint(max: Long = GenUiLimits.MAX_REVISION): Long {
      var value = 0L
      for (i in 0 until 8) {
        val b = byte()
        value = value or ((b and 0x7f).toLong() shl (7 * i))
        if (b and 0x80 == 0) {
          if (b == 0 && i > 0) throw GenUiAstRejected("NONCANONICAL", "overlong varint")
          if (value > max) throw GenUiAstRejected("BAD_VARINT", "varint out of range")
          return value
        }
      }
      throw GenUiAstRejected("BAD_VARINT", "varint too long")
    }
    fun f64(): Double {
      if (pos + 8 > end) throw GenUiAstRejected("TRUNCATED", "unexpected end of frame")
      var bits = 0L
      for (i in 7 downTo 0) bits = (bits shl 8) or (bytes[pos + i].toLong() and 0xff)
      pos += 8
      return java.lang.Double.longBitsToDouble(bits)
    }
  }

  private fun ref(input: Reader, strings: List<String>): String {
    val index = input.varuint(GenUiLimits.MAX_STRINGS.toLong())
    if (index >= strings.size) throw GenUiAstRejected("BAD_REF", "string $index")
    return strings[index.toInt()]
  }

  private fun readValue(input: Reader, strings: List<String>, depth: Int): Any? {
    if (depth > GenUiLimits.MAX_DEPTH) throw GenUiAstRejected("TOO_DEEP", "value nesting")
    return when (val tag = input.byte()) {
      V_NULL -> null
      V_FALSE -> false
      V_TRUE -> true
      V_UINT -> input.varuint(GenUiLimits.MAX_SAFE_INTEGER)
      V_NINT -> -1 - input.varuint(GenUiLimits.MAX_SAFE_INTEGER - 1)
      V_F64 -> {
        val value = input.f64()
        if (!value.isFinite()) throw GenUiAstRejected("BAD_VALUE", "non-finite number")
        if (isSafeIntegral(value)) throw GenUiAstRejected("NONCANONICAL", "integral float")
        value
      }
      V_STRING -> ref(input, strings)
      V_LIST -> {
        val count = input.varuint(GenUiLimits.MAX_CHILDREN.toLong()).toInt()
        val list = ArrayList<Any?>(count)
        repeat(count) { list += readValue(input, strings, depth + 1) }
        list
      }
      V_MAP -> readMap(input, strings, input.varuint(GenUiLimits.MAX_PROPS.toLong()).toInt(), depth + 1, nested = true)
      else -> throw GenUiAstRejected("BAD_VALUE", "value tag $tag")
    }
  }

  private fun readMap(input: Reader, strings: List<String>, count: Int, childDepth: Int, nested: Boolean): Map<String, Any?> {
    val map = LinkedHashMap<String, Any?>(count * 2)
    var previous: String? = null
    repeat(count) {
      val key = ref(input, strings)
      if (nested && key.length > GenUiLimits.MAX_NESTED_KEY) throw GenUiAstRejected("BAD_VALUE", "map key too long")
      if (previous != null && previous!! >= key) throw GenUiAstRejected("NONCANONICAL", if (nested) "map keys out of order" else "prop keys out of order")
      previous = key
      map[key] = readValue(input, strings, childDepth)
    }
    return map
  }

  private fun readIds(input: Reader, strings: List<String>): List<String> {
    val count = input.varuint(GenUiLimits.MAX_CHILDREN.toLong()).toInt()
    return List(count) { GenUiSchema.checkNodeId(ref(input, strings)) }
  }

  /**
   * Parses and integrity-checks [bytes]: size, magic, version, flags, SHA-256 trailer, bounds, depth,
   * limits, canonical form and prop schema. The Ed25519 trailer is returned for [GenUiFrameVerifier];
   * tree invariants are [GenUiPatchEngine]'s job.
   */
  fun decode(bytes: ByteArray): DecodedGenUiFrame {
    if (bytes.size > GenUiLimits.MAX_FRAME_BYTES) throw GenUiAstRejected("TOO_LARGE", "${bytes.size} bytes")
    if (bytes.size < 4) throw GenUiAstRejected("TRUNCATED", "header")
    if ((bytes[0].toInt() and 0xff) != MAGIC_0 || (bytes[1].toInt() and 0xff) != MAGIC_1) throw GenUiAstRejected("BAD_MAGIC", "not a genui-ast frame")
    if (bytes[2].toInt() != VERSION) throw GenUiAstRejected("BAD_VERSION", (bytes[2].toInt() and 0xff).toString())
    val flags = bytes[3].toInt() and 0xff
    if (flags and (FLAG_SHA or FLAG_SIG).inv() != 0) throw GenUiAstRejected("BAD_FLAGS", flags.toString())
    val hasSha = flags and FLAG_SHA != 0
    val hasSig = flags and FLAG_SIG != 0
    val sigLength = if (hasSig) KEY_ID_BYTES + SIGNATURE_BYTES else 0
    val bodyEnd = bytes.size - sigLength - (if (hasSha) SHA_BYTES else 0)
    if (bodyEnd < 4) throw GenUiAstRejected("TRUNCATED", "trailer")
    if (hasSha) {
      val digest = sha256(bytes, bodyEnd)
      for (i in 0 until SHA_BYTES) if (digest[i] != bytes[bodyEnd + i]) throw GenUiAstRejected("SHA_MISMATCH", "frame digest")
    }
    val input = Reader(bytes, 4, bodyEnd)
    val base = input.varuint()
    val target = input.varuint()
    if (target <= base) throw GenUiAstRejected("BAD_REVISION", "target must be greater than base")
    val stringCount = input.varuint(GenUiLimits.MAX_STRINGS.toLong()).toInt()
    val strings = ArrayList<String>(minOf(stringCount, 1024))
    repeat(stringCount) {
      val length = input.varuint(GenUiLimits.MAX_STRING_BYTES.toLong()).toInt()
      if (input.pos + length > input.end) throw GenUiAstRejected("TRUNCATED", "string")
      strings += utf8Decode(bytes, input.pos, length)
      input.pos += length
    }
    val opCount = input.varuint(GenUiLimits.MAX_OPS.toLong()).toInt()
    val ops = ArrayList<GenUiOp>(minOf(opCount, 1024))
    repeat(opCount) {
      val code = input.byte()
      val id = GenUiSchema.checkNodeId(ref(input, strings))
      ops += when (code) {
        OP_SET_ROOT -> GenUiOp.SetRoot(id)
        OP_REMOVE -> GenUiOp.Remove(id)
        OP_UPSERT -> {
          val type = GenUiType.fromTag(input.byte())
          val props = readMap(input, strings, input.varuint(GenUiLimits.MAX_PROPS.toLong()).toInt(), 1, nested = false)
          GenUiSchema.checkProps(type, props)
          GenUiOp.Upsert(id, type, props, readIds(input, strings))
        }
        OP_PATCH -> {
          val set = readMap(input, strings, input.varuint(GenUiLimits.MAX_PROPS.toLong()).toInt(), 1, nested = false)
          val count = input.varuint(GenUiLimits.MAX_PROPS.toLong()).toInt()
          val unset = ArrayList<String>(count)
          repeat(count) {
            val key = ref(input, strings)
            if (unset.isNotEmpty() && unset.last() >= key) throw GenUiAstRejected("NONCANONICAL", "unset keys out of order")
            if (key in set) throw GenUiAstRejected("NONCANONICAL", "prop $key both set and unset")
            unset += key
          }
          GenUiOp.PatchProps(id, set, unset)
        }
        OP_REORDER -> GenUiOp.Reorder(id, readIds(input, strings))
        else -> throw GenUiAstRejected("BAD_OP", "op $code")
      }
    }
    if (input.pos != bodyEnd) throw GenUiAstRejected("TRAILING_BYTES", "${bodyEnd - input.pos} bytes")
    val signature = if (hasSig) {
      val at = bytes.size - sigLength
      GenUiFrameSignature(bytes.copyOfRange(at, at + KEY_ID_BYTES), bytes.copyOfRange(at + KEY_ID_BYTES, bytes.size), at)
    } else null
    return DecodedGenUiFrame(GenUiFrame(base, target, ops), hasSha, signature)
  }

  // ---- helpers ----------------------------------------------------------------------------------------

  private fun isSafeIntegral(value: Double): Boolean =
    value == Math.rint(value) && Math.abs(value) <= GenUiLimits.MAX_SAFE_INTEGER.toDouble()

  /** Canonical number form shared with JS: safe integers are [Long], other finite numbers [Double]. */
  fun normalizeNumber(value: Any?): Any? = when (value) {
    is Int -> value.toLong()
    is Short -> value.toLong()
    is Byte -> value.toLong()
    is Long -> if (Math.abs(value) <= GenUiLimits.MAX_SAFE_INTEGER) value else throw GenUiAstRejected("BAD_VALUE", "integer outside ±(2^53-1)")
    is Float -> normalizeNumber(value.toDouble())
    is Double -> when {
      !value.isFinite() -> throw GenUiAstRejected("BAD_VALUE", "non-finite number")
      isSafeIntegral(value) -> value.toLong()
      else -> value
    }
    is Number -> normalizeNumber(value.toDouble())
    else -> value
  }

  /** UTF-16 code-unit order, the same as JS `<` and Kotlin `String.compareTo`. */
  private fun sortedKeys(map: Map<*, *>): List<String> =
    map.keys.map { it as? String ?: throw GenUiAstRejected("BAD_VALUE", "map key must be a string") }.sorted()

  private fun utf8Encode(text: String): ByteArray {
    val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
      val buffer = encoder.encode(CharBuffer.wrap(text))
      ByteArray(buffer.remaining()).also { buffer.get(it) }
    } catch (e: CharacterCodingException) {
      throw GenUiAstRejected("BAD_STRING", "lone surrogate")
    }
  }

  private fun utf8Decode(bytes: ByteArray, offset: Int, length: Int): String {
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
      decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (e: CharacterCodingException) {
      throw GenUiAstRejected("BAD_STRING", "invalid UTF-8")
    }
  }

  internal fun sha256(bytes: ByteArray, length: Int): ByteArray =
    MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest()

  fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

  fun fromHex(text: String): ByteArray {
    require(text.length % 2 == 0) { "odd hex length" }
    return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
  }

  // ---- JSON debug form --------------------------------------------------------------------------------

  /** org.json value → canonical GenUI value (numbers normalised, JSONObject.NULL → null). */
  fun fromJsonValue(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> LinkedHashMap<String, Any?>().also { map -> value.keys().asSequence().sorted().forEach { map[it] = fromJsonValue(value.get(it)) } }
    is JSONArray -> List(value.length()) { fromJsonValue(value.get(it)) }
    is Number -> normalizeNumber(value)
    is Boolean, is String -> value
    else -> throw GenUiAstRejected("BAD_VALUE", value.javaClass.simpleName)
  }

  @Suppress("UNCHECKED_CAST")
  private fun props(value: Any?): Map<String, Any?> =
    fromJsonValue(value ?: JSONObject()) as? Map<String, Any?> ?: throw GenUiAstRejected("BAD_VALUE", "props must be an object")

  private fun ids(value: Any?): List<String> {
    val array = value as? JSONArray ?: throw GenUiAstRejected("BAD_VALUE", "ids must be a list")
    return List(array.length()) { GenUiSchema.checkNodeId(array.getString(it)) }
  }

  fun toJsonValue(value: Any?): Any? = when (value) {
    null -> JSONObject.NULL
    is Map<*, *> -> JSONObject().also { json ->
      @Suppress("UNCHECKED_CAST") val map = value as Map<Any?, Any?>
      for (key in sortedKeys(map)) json.put(key, toJsonValue(map[key]))
    }
    is List<*> -> JSONArray().also { json -> value.forEach { json.put(toJsonValue(it)) } }
    else -> value
  }

  fun frameToJson(frame: GenUiFrame): JSONObject = JSONObject()
    .put("schema", SCHEMA).put("base", frame.base).put("target", frame.target)
    .put("ops", JSONArray().also { list ->
      for (op in frame.ops) {
        val json = JSONObject().put("op", op.wireName).put("id", op.id)
        when (op) {
          is GenUiOp.Upsert -> json.put("type", op.type.name).put("props", toJsonValue(op.props)).put("children", JSONArray(op.children))
          is GenUiOp.PatchProps -> json.put("set", toJsonValue(op.set)).put("unset", JSONArray(op.unset))
          is GenUiOp.Reorder -> json.put("children", JSONArray(op.children))
          else -> Unit
        }
        list.put(json)
      }
    })

  fun frameFromJson(json: JSONObject): GenUiFrame {
    if (json.optString("schema") != SCHEMA) throw GenUiAstRejected("BAD_VERSION", "schema")
    val list = json.optJSONArray("ops") ?: throw GenUiAstRejected("BAD_OP", "ops")
    val ops = List(list.length()) { i ->
      val op = list.getJSONObject(i)
      val id = GenUiSchema.checkNodeId(op.optString("id"))
      when (op.optString("op")) {
        "SET_ROOT" -> GenUiOp.SetRoot(id)
        "REMOVE_NODE" -> GenUiOp.Remove(id)
        "UPSERT_NODE" -> GenUiOp.Upsert(id, GenUiType.fromName(op.optString("type")), props(op.opt("props")), ids(op.opt("children") ?: JSONArray()))
        "PATCH_PROPS" -> GenUiOp.PatchProps(id, props(op.opt("set")), ids(op.opt("unset") ?: JSONArray()))
        "REORDER_CHILDREN" -> GenUiOp.Reorder(id, ids(op.opt("children")))
        else -> throw GenUiAstRejected("BAD_OP", op.optString("op"))
      }
    }
    ops.forEach(::checkOp)
    return GenUiFrame(json.optLong("base"), json.optLong("target"), ops)
  }

  fun treeFromJson(json: JSONObject): Pair<String?, Map<String, GenUiNode>> {
    val nodes = LinkedHashMap<String, GenUiNode>()
    val raw = json.optJSONObject("nodes") ?: JSONObject()
    for (id in raw.keys().asSequence().sorted()) {
      val node = raw.getJSONObject(id)
      val type = GenUiType.fromName(node.optString("type"))
      val props = props(node.opt("props"))
      GenUiSchema.checkProps(type, props)
      nodes[GenUiSchema.checkNodeId(id)] = GenUiNode(type, props, ids(node.opt("children") ?: JSONArray()))
    }
    val root = if (json.isNull("root")) null else GenUiSchema.checkNodeId(json.getString("root"))
    return root to nodes
  }

  fun treeToJson(root: String?, nodes: Map<String, GenUiNode>): JSONObject = JSONObject()
    .put("schema", TREE_SCHEMA).put("root", root ?: JSONObject.NULL)
    .put("nodes", JSONObject().also { json ->
      for (id in nodes.keys.sorted()) {
        val node = nodes.getValue(id)
        json.put(id, JSONObject().put("type", node.type.name).put("props", toJsonValue(node.props)).put("children", JSONArray(node.children)))
      }
    })
}
