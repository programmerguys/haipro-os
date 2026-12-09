/**
 * Compact binary codec for `haipro.genui-ast/1` frames (wire spec: docs/genui-ast.md) plus the JSON
 * debug form. Canonical encoding: strings are interned in first-use order, map keys are sorted by
 * UTF-16 code units, integers within ±(2^53−1) are varints and everything else is float64, varints are
 * minimal. The decoder refuses anything non-canonical, so one frame has exactly one byte encoding and
 * Kotlin's GenUiAstCodec reproduces the same bytes.
 */
import {
  FLAG, GENUI_AST_SCHEMA, GENUI_AST_TREE_SCHEMA, GENUI_LIMITS, GENUI_TYPES, MAGIC_0, MAGIC_1, OP, VALUE, WIRE_VERSION,
  checkNodeId, checkProps, genUiTypeTag, isGenUiType, reject, sortedKeys,
  type GenUiFrame, type GenUiNode, type GenUiOp, type GenUiProps, type GenUiTree, type GenUiType, type GenUiValue,
} from './genuiAstProtocol.ts';
import {sha256, utf8Decode, utf8Encode} from './genuiBytes.ts';

const MAX_SAFE = Number.MAX_SAFE_INTEGER;
const MAX_NESTED_KEY = 256;
export const SHA_BYTES = 32;
export const KEY_ID_BYTES = 8;
export const SIGNATURE_BYTES = 64;

/** Detached Ed25519 signer: 8-byte key id (first 8 bytes of SHA-256(SPKI), same as M1.1) + 64-byte signature. */
export type GenUiSigner = (signed: Uint8Array) => {keyId: Uint8Array; signature: Uint8Array};

export interface EncodeOptions {
  /** Append the SHA-256 integrity trailer (default true). */
  sha256?: boolean;
  sign?: GenUiSigner;
}

class Writer {
  bytes = new Uint8Array(256);
  length = 0;
  private ensure(extra: number) {
    if (this.length + extra <= this.bytes.length) return;
    let size = this.bytes.length * 2;
    while (size < this.length + extra) size *= 2;
    const next = new Uint8Array(size);
    next.set(this.bytes.subarray(0, this.length));
    this.bytes = next;
  }
  byte(value: number) { this.ensure(1); this.bytes[this.length++] = value; }
  raw(data: Uint8Array) { this.ensure(data.length); this.bytes.set(data, this.length); this.length += data.length; }
  varuint(value: number) {
    this.ensure(8);
    let v = value;
    while (v >= 0x80) { this.bytes[this.length++] = (v % 0x80) | 0x80; v = Math.floor(v / 0x80); }
    this.bytes[this.length++] = v;
  }
  f64(value: number) {
    this.ensure(8);
    new DataView(this.bytes.buffer, this.bytes.byteOffset).setFloat64(this.length, value, true);
    this.length += 8;
  }
  view(): Uint8Array { return this.bytes.subarray(0, this.length); }
}

class StringPool {
  readonly index = new Map<string, number>();
  readonly encoded: Uint8Array[] = [];
  ref(text: string): number {
    let id = this.index.get(text);
    if (id === undefined) {
      const bytes = utf8Encode(text);
      if (bytes.length > GENUI_LIMITS.maxStringBytes) reject('LIMIT', 'string too long');
      id = this.encoded.length;
      if (id >= GENUI_LIMITS.maxStrings) reject('LIMIT', 'too many strings');
      this.index.set(text, id);
      this.encoded.push(bytes);
    }
    return id;
  }
}

function writeValue(out: Writer, pool: StringPool, value: GenUiValue, depth: number): void {
  if (depth > GENUI_LIMITS.maxDepth) reject('TOO_DEEP', 'value nesting');
  if (value === null) return out.byte(VALUE.NULL);
  if (value === false) return out.byte(VALUE.FALSE);
  if (value === true) return out.byte(VALUE.TRUE);
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) reject('BAD_VALUE', 'non-finite number');
    if (Number.isInteger(value) && Math.abs(value) <= MAX_SAFE) {
      if (value >= 0) { out.byte(VALUE.UINT); out.varuint(value); } else { out.byte(VALUE.NINT); out.varuint(-1 - value); }
      return;
    }
    out.byte(VALUE.F64);
    return out.f64(value);
  }
  if (typeof value === 'string') { out.byte(VALUE.STRING); return out.varuint(pool.ref(value)); }
  if (Array.isArray(value)) {
    if (value.length > GENUI_LIMITS.maxChildren) reject('LIMIT', 'list too long');
    out.byte(VALUE.LIST);
    out.varuint(value.length);
    for (const item of value) writeValue(out, pool, item, depth + 1);
    return;
  }
  if (typeof value === 'object') {
    const keys = sortedKeys(value);
    if (keys.length > GENUI_LIMITS.maxProps) reject('LIMIT', 'map too large');
    out.byte(VALUE.MAP);
    out.varuint(keys.length);
    for (const key of keys) {
      if (key.length > MAX_NESTED_KEY) reject('BAD_VALUE', 'map key too long');
      out.varuint(pool.ref(key));
      writeValue(out, pool, value[key], depth + 1);
    }
    return;
  }
  reject('BAD_VALUE', typeof value);
}

function writeProps(out: Writer, pool: StringPool, props: GenUiProps): void {
  const keys = sortedKeys(props);
  out.varuint(keys.length);
  for (const key of keys) { out.varuint(pool.ref(key)); writeValue(out, pool, props[key], 1); }
}

function writeIds(out: Writer, pool: StringPool, ids: string[]): void {
  if (ids.length > GENUI_LIMITS.maxChildren) reject('LIMIT', 'too many children');
  out.varuint(ids.length);
  for (const id of ids) out.varuint(pool.ref(checkNodeId(id)));
}

function checkRevision(value: number, what: string): number {
  if (!Number.isInteger(value) || value < 0 || value > GENUI_LIMITS.maxRevision) reject('BAD_REVISION', what);
  return value;
}

/** Validates one op the same way the decoder does, so the encoder never emits a frame Kotlin would refuse. */
export function checkOp(op: GenUiOp): void {
  checkNodeId(op.id);
  if (op.op === 'UPSERT_NODE') {
    if (!isGenUiType(op.type)) reject('BAD_TYPE', String(op.type));
    checkProps(op.type, op.props);
  } else if (op.op === 'PATCH_PROPS') {
    for (const key of op.unset) if (key in op.set) reject('NONCANONICAL', `prop ${key} both set and unset`);
    if (new Set(op.unset).size !== op.unset.length) reject('NONCANONICAL', 'duplicate unset');
  }
}

export function encodeFrame(frame: GenUiFrame, options: EncodeOptions = {}): Uint8Array {
  const base = checkRevision(frame.base, 'base'), target = checkRevision(frame.target, 'target');
  if (target <= base) reject('BAD_REVISION', 'target must be greater than base');
  if (frame.ops.length > GENUI_LIMITS.maxOps) reject('LIMIT', 'too many ops');
  const pool = new StringPool();
  const body = new Writer();
  body.varuint(frame.ops.length);
  for (const op of frame.ops) {
    checkOp(op);
    const id = pool.ref(op.id);
    switch (op.op) {
      case 'SET_ROOT': body.byte(OP.SET_ROOT); body.varuint(id); break;
      case 'REMOVE_NODE': body.byte(OP.REMOVE_NODE); body.varuint(id); break;
      case 'UPSERT_NODE':
        body.byte(OP.UPSERT_NODE); body.varuint(id); body.byte(genUiTypeTag(op.type));
        writeProps(body, pool, op.props);
        writeIds(body, pool, op.children);
        break;
      case 'PATCH_PROPS': {
        body.byte(OP.PATCH_PROPS); body.varuint(id);
        writeProps(body, pool, op.set);
        const unset = [...op.unset].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
        body.varuint(unset.length);
        for (const key of unset) body.varuint(pool.ref(key));
        break;
      }
      case 'REORDER_CHILDREN': body.byte(OP.REORDER_CHILDREN); body.varuint(id); writeIds(body, pool, op.children); break;
      default: reject('BAD_OP', JSON.stringify(op));
    }
  }
  const useSha = options.sha256 !== false;
  const out = new Writer();
  out.byte(MAGIC_0); out.byte(MAGIC_1); out.byte(WIRE_VERSION);
  out.byte((useSha ? FLAG.SHA256 : 0) | (options.sign ? FLAG.ED25519 : 0));
  out.varuint(base); out.varuint(target);
  out.varuint(pool.encoded.length);
  for (const text of pool.encoded) { out.varuint(text.length); out.raw(text); }
  out.raw(body.view());
  if (useSha) out.raw(sha256(out.bytes, out.length));
  if (options.sign) {
    const {keyId, signature} = options.sign(out.view().slice());
    if (keyId.length !== KEY_ID_BYTES || signature.length !== SIGNATURE_BYTES) reject('BAD_SIGNATURE', 'signer output size');
    out.raw(keyId); out.raw(signature);
  }
  if (out.length > GENUI_LIMITS.maxFrameBytes) reject('TOO_LARGE', `${out.length} bytes`);
  return out.view().slice();
}

export interface DecodedFrame {
  frame: GenUiFrame;
  /** Present when the frame carries an Ed25519 trailer; `signed` is the byte range the signature covers. */
  signature?: {keyId: Uint8Array; signature: Uint8Array; signed: Uint8Array};
  hasSha: boolean;
}

class Reader {
  pos: number;
  readonly bytes: Uint8Array;
  readonly end: number;
  constructor(bytes: Uint8Array, start: number, end: number) { this.bytes = bytes; this.pos = start; this.end = end; }
  byte(): number { if (this.pos >= this.end) reject('TRUNCATED', 'unexpected end of frame'); return this.bytes[this.pos++]; }
  varuint(max: number = GENUI_LIMITS.maxRevision): number {
    let value = 0, scale = 1;
    for (let i = 0; i < 8; i += 1) {
      const b = this.byte();
      value += (b & 0x7f) * scale;
      if ((b & 0x80) === 0) {
        if (b === 0 && i > 0) reject('NONCANONICAL', 'overlong varint');
        if (value > max) reject('BAD_VARINT', 'varint out of range');
        return value;
      }
      scale *= 0x80;
    }
    return reject('BAD_VARINT', 'varint too long');
  }
  f64(): number {
    if (this.pos + 8 > this.end) reject('TRUNCATED', 'unexpected end of frame');
    const value = new DataView(this.bytes.buffer, this.bytes.byteOffset).getFloat64(this.pos, true);
    this.pos += 8;
    return value;
  }
}

function readValue(input: Reader, strings: string[], depth: number): GenUiValue {
  if (depth > GENUI_LIMITS.maxDepth) reject('TOO_DEEP', 'value nesting');
  const tag = input.byte();
  switch (tag) {
    case VALUE.NULL: return null;
    case VALUE.FALSE: return false;
    case VALUE.TRUE: return true;
    case VALUE.UINT: return input.varuint(MAX_SAFE);
    case VALUE.NINT: return -1 - input.varuint(MAX_SAFE - 1);
    case VALUE.F64: {
      const value = input.f64();
      if (!Number.isFinite(value)) reject('BAD_VALUE', 'non-finite number');
      if (Number.isInteger(value) && Math.abs(value) <= MAX_SAFE) reject('NONCANONICAL', 'integral float');
      return value;
    }
    case VALUE.STRING: return ref(input, strings);
    case VALUE.LIST: {
      const count = input.varuint(GENUI_LIMITS.maxChildren);
      const list: GenUiValue[] = [];
      for (let i = 0; i < count; i += 1) list.push(readValue(input, strings, depth + 1));
      return list;
    }
    case VALUE.MAP: {
      const count = input.varuint(GENUI_LIMITS.maxProps);
      const map: {[key: string]: GenUiValue} = {};
      let previous: string | null = null;
      for (let i = 0; i < count; i += 1) {
        const key = ref(input, strings);
        if (key.length > MAX_NESTED_KEY) reject('BAD_VALUE', 'map key too long');
        if (previous !== null && !(previous < key)) reject('NONCANONICAL', 'map keys out of order');
        previous = key;
        map[key] = readValue(input, strings, depth + 1);
      }
      return map;
    }
    default: return reject('BAD_VALUE', `value tag ${tag}`);
  }
}

const ref = (input: Reader, strings: string[]): string => {
  const index = input.varuint(GENUI_LIMITS.maxStrings);
  if (index >= strings.length) reject('BAD_REF', `string ${index}`);
  return strings[index];
};

function readProps(input: Reader, strings: string[]): GenUiProps {
  return readValueMap(input, strings, input.varuint(GENUI_LIMITS.maxProps));
}

function readValueMap(input: Reader, strings: string[], count: number): GenUiProps {
  const props: GenUiProps = {};
  let previous: string | null = null;
  for (let i = 0; i < count; i += 1) {
    const key = ref(input, strings);
    if (previous !== null && !(previous < key)) reject('NONCANONICAL', 'prop keys out of order');
    previous = key;
    props[key] = readValue(input, strings, 1);
  }
  return props;
}

function readIds(input: Reader, strings: string[]): string[] {
  const count = input.varuint(GENUI_LIMITS.maxChildren);
  const ids: string[] = [];
  for (let i = 0; i < count; i += 1) ids.push(checkNodeId(ref(input, strings)));
  return ids;
}

/**
 * Parses and integrity-checks a frame. Bounds, depth, limits, canonical form and the SHA-256 trailer
 * are enforced here; the Ed25519 signature (when present) is returned for the caller to verify against
 * its trust anchors, and tree-level rules (parents, cycles, orphans) are the patch engine's job.
 */
export function decodeFrame(bytes: Uint8Array): DecodedFrame {
  if (bytes.length > GENUI_LIMITS.maxFrameBytes) reject('TOO_LARGE', `${bytes.length} bytes`);
  if (bytes.length < 4) reject('TRUNCATED', 'header');
  if (bytes[0] !== MAGIC_0 || bytes[1] !== MAGIC_1) reject('BAD_MAGIC', 'not a genui-ast frame');
  if (bytes[2] !== WIRE_VERSION) reject('BAD_VERSION', String(bytes[2]));
  const flags = bytes[3];
  if ((flags & ~(FLAG.SHA256 | FLAG.ED25519)) !== 0) reject('BAD_FLAGS', String(flags));
  const hasSha = (flags & FLAG.SHA256) !== 0, hasSig = (flags & FLAG.ED25519) !== 0;
  const sigLength = hasSig ? KEY_ID_BYTES + SIGNATURE_BYTES : 0;
  const bodyEnd = bytes.length - sigLength - (hasSha ? SHA_BYTES : 0);
  if (bodyEnd < 4) reject('TRUNCATED', 'trailer');
  if (hasSha) {
    const digest = sha256(bytes, bodyEnd);
    for (let i = 0; i < SHA_BYTES; i += 1) if (digest[i] !== bytes[bodyEnd + i]) reject('SHA_MISMATCH', 'frame digest');
  }
  const input = new Reader(bytes, 4, bodyEnd);
  const base = input.varuint(), target = input.varuint();
  if (target <= base) reject('BAD_REVISION', 'target must be greater than base');
  const stringCount = input.varuint(GENUI_LIMITS.maxStrings);
  const strings: string[] = [];
  for (let i = 0; i < stringCount; i += 1) {
    const length = input.varuint(GENUI_LIMITS.maxStringBytes);
    if (input.pos + length > input.end) reject('TRUNCATED', 'string');
    strings.push(utf8Decode(bytes, input.pos, input.pos + length));
    input.pos += length;
  }
  const opCount = input.varuint(GENUI_LIMITS.maxOps);
  const ops: GenUiOp[] = [];
  for (let i = 0; i < opCount; i += 1) {
    const code = input.byte();
    const id = checkNodeId(ref(input, strings));
    if (code === OP.SET_ROOT) ops.push({op: 'SET_ROOT', id});
    else if (code === OP.REMOVE_NODE) ops.push({op: 'REMOVE_NODE', id});
    else if (code === OP.UPSERT_NODE) {
      const tag = input.byte();
      if (tag < 1 || tag > GENUI_TYPES.length) reject('BAD_TYPE', `type tag ${tag}`);
      const type = GENUI_TYPES[tag - 1];
      const props = readProps(input, strings);
      checkProps(type, props);
      ops.push({op: 'UPSERT_NODE', id, type, props, children: readIds(input, strings)});
    } else if (code === OP.PATCH_PROPS) {
      const set = readProps(input, strings);
      const count = input.varuint(GENUI_LIMITS.maxProps);
      const unset: string[] = [];
      for (let k = 0; k < count; k += 1) {
        const key = ref(input, strings);
        if (unset.length && !(unset[unset.length - 1] < key)) reject('NONCANONICAL', 'unset keys out of order');
        if (key in set) reject('NONCANONICAL', `prop ${key} both set and unset`);
        unset.push(key);
      }
      ops.push({op: 'PATCH_PROPS', id, set, unset});
    } else if (code === OP.REORDER_CHILDREN) ops.push({op: 'REORDER_CHILDREN', id, children: readIds(input, strings)});
    else reject('BAD_OP', `op ${code}`);
  }
  if (input.pos !== bodyEnd) reject('TRAILING_BYTES', `${bodyEnd - input.pos} bytes`);
  const decoded: DecodedFrame = {frame: {base, target, ops}, hasSha};
  if (hasSig) {
    const at = bytes.length - sigLength;
    decoded.signature = {keyId: bytes.slice(at, at + KEY_ID_BYTES), signature: bytes.slice(at + KEY_ID_BYTES), signed: bytes.subarray(0, at)};
  }
  return decoded;
}

// ---- JSON debug form -------------------------------------------------------------------------------

type JsonRecord = {[key: string]: unknown};
const asRecord = (value: unknown, what: string): JsonRecord =>
  (typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as JsonRecord) : reject('BAD_VALUE', `${what} must be an object`));
const asIds = (value: unknown, what: string): string[] =>
  (Array.isArray(value) ? value.map(checkNodeId) : reject('BAD_VALUE', `${what} must be a list`));
const asType = (value: unknown): GenUiType => (isGenUiType(value) ? value : reject('BAD_TYPE', String(value)));

export function frameToJson(frame: GenUiFrame): JsonRecord {
  return {schema: GENUI_AST_SCHEMA, base: frame.base, target: frame.target, ops: frame.ops.map((op) => ({...op}))};
}

export function frameFromJson(json: unknown): GenUiFrame {
  const root = asRecord(json, 'frame');
  if (root.schema !== GENUI_AST_SCHEMA) reject('BAD_VERSION', 'schema');
  if (!Array.isArray(root.ops)) reject('BAD_OP', 'ops');
  const ops = (root.ops as unknown[]).map((raw): GenUiOp => {
    const op = asRecord(raw, 'op');
    const id = checkNodeId(op.id);
    switch (op.op) {
      case 'SET_ROOT': return {op: 'SET_ROOT', id};
      case 'REMOVE_NODE': return {op: 'REMOVE_NODE', id};
      case 'UPSERT_NODE': return {op: 'UPSERT_NODE', id, type: asType(op.type), props: asRecord(op.props ?? {}, 'props') as GenUiProps, children: asIds(op.children ?? [], 'children')};
      case 'PATCH_PROPS': return {op: 'PATCH_PROPS', id, set: asRecord(op.set ?? {}, 'set') as GenUiProps, unset: asIds(op.unset ?? [], 'unset')};
      case 'REORDER_CHILDREN': return {op: 'REORDER_CHILDREN', id, children: asIds(op.children, 'children')};
      default: return reject('BAD_OP', String(op.op));
    }
  });
  const frame = {base: Number(root.base), target: Number(root.target), ops};
  for (const op of ops) checkOp(op);
  return frame;
}

export function treeToJson(tree: GenUiTree): JsonRecord {
  const nodes: JsonRecord = {};
  for (const id of sortedKeys(tree.nodes)) {
    const node = tree.nodes[id];
    nodes[id] = {type: node.type, props: node.props, children: node.children};
  }
  return {schema: GENUI_AST_TREE_SCHEMA, root: tree.root, nodes};
}

export function treeFromJson(json: unknown): GenUiTree {
  const root = asRecord(json, 'tree');
  if (root.schema !== undefined && root.schema !== GENUI_AST_TREE_SCHEMA) reject('BAD_VERSION', 'tree schema');
  const nodes: {[id: string]: GenUiNode} = {};
  for (const [id, raw] of Object.entries(asRecord(root.nodes ?? {}, 'nodes'))) {
    const node = asRecord(raw, `node ${id}`);
    const type = asType(node.type);
    const props = asRecord(node.props ?? {}, 'props') as GenUiProps;
    checkProps(type, props);
    nodes[checkNodeId(id)] = {type, props, children: asIds(node.children ?? [], 'children')};
  }
  return {root: root.root == null ? null : checkNodeId(root.root), nodes};
}

/** Canonical JSON text (sorted keys at every level) for byte-stable comparisons and digests. */
export function canonicalJson(value: unknown): string {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  const record = value as JsonRecord;
  return `{${sortedKeys(record).filter((k) => record[k] !== undefined).map((k) => `${JSON.stringify(k)}:${canonicalJson(record[k])}`).join(',')}}`;
}
