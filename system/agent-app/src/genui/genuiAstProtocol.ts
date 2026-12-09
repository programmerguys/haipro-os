/**
 * L1 GenUI AST protocol `haipro.genui-ast/1`: the shared contract between the TypeScript diff compiler
 * (genuiAstCompiler.ts) and the Kotlin patch engine (modules/taku-agent/.../bridge/genui). Both sides
 * must agree byte for byte; docs/genui-ast.md is the wire specification and the cross-language fixture
 * (modules/taku-agent/android/src/test/resources/genui/cases.json) pins it.
 *
 * A tree is a flat map of nodes keyed by a stable `nodeId` (the json-render `Spec` shape), so a patch
 * addresses one node in O(1) instead of walking or rebuilding the tree.
 */

export const GENUI_AST_SCHEMA = 'haipro.genui-ast/1';
export const GENUI_AST_TREE_SCHEMA = 'haipro.genui-ast-tree/1';

/** Hard limits. Kotlin mirrors them in GenUiLimits; a frame over any of them is refused whole. */
export const GENUI_LIMITS = {
  /** Encoded frame, header to trailer inclusive. */
  maxFrameBytes: 256 * 1024,
  /** Node depth from the root (root = 1) and value nesting inside props. */
  maxDepth: 32,
  maxNodes: 4096,
  maxChildren: 1024,
  maxOps: 16384,
  maxStrings: 65535,
  /** UTF-8 bytes of a single string-table entry. */
  maxStringBytes: 16 * 1024,
  maxProps: 64,
  maxRevision: 0xffffffff,
} as const;

/** Wire tags. Never renumber: a new primitive or op gets a new tag and a protocol version bump. */
export const GENUI_TYPES = ['Box', 'Row', 'Column', 'Text', 'Metric', 'Progress', 'Badge', 'Button', 'List', 'Divider'] as const;
export type GenUiType = (typeof GENUI_TYPES)[number];
/** Tag on the wire = index + 1. */
export const genUiTypeTag = (type: GenUiType): number => GENUI_TYPES.indexOf(type) + 1;
export const CONTAINER_TYPES: ReadonlySet<GenUiType> = new Set<GenUiType>(['Box', 'Row', 'Column', 'List']);

export const OP = {SET_ROOT: 1, UPSERT_NODE: 2, PATCH_PROPS: 3, REMOVE_NODE: 4, REORDER_CHILDREN: 5} as const;
export const VALUE = {NULL: 0, FALSE: 1, TRUE: 2, UINT: 3, NINT: 4, F64: 5, STRING: 6, LIST: 7, MAP: 8} as const;
export const FLAG = {SHA256: 1, ED25519: 2} as const;
export const MAGIC_0 = 0x48; // 'H'
export const MAGIC_1 = 0x47; // 'G'
export const WIRE_VERSION = 1;

export type GenUiValue = null | boolean | number | string | GenUiValue[] | {[key: string]: GenUiValue};
export type GenUiProps = {[key: string]: GenUiValue};

export interface GenUiNode {type: GenUiType; props: GenUiProps; children: string[]}
export interface GenUiTree {root: string | null; nodes: {[id: string]: GenUiNode}}

export type GenUiOp =
  | {op: 'SET_ROOT'; id: string}
  | {op: 'UPSERT_NODE'; id: string; type: GenUiType; props: GenUiProps; children: string[]}
  | {op: 'PATCH_PROPS'; id: string; set: GenUiProps; unset: string[]}
  | {op: 'REMOVE_NODE'; id: string}
  | {op: 'REORDER_CHILDREN'; id: string; children: string[]};

export interface GenUiFrame {base: number; target: number; ops: GenUiOp[]}

/** Stable reason codes, identical to Kotlin's GenUiAstRejected.code. */
export type GenUiRejectCode =
  | 'TOO_LARGE' | 'TRUNCATED' | 'BAD_MAGIC' | 'BAD_VERSION' | 'BAD_FLAGS' | 'BAD_VARINT' | 'BAD_STRING'
  | 'BAD_REF' | 'BAD_OP' | 'BAD_TYPE' | 'BAD_VALUE' | 'NONCANONICAL' | 'TRAILING_BYTES' | 'TOO_DEEP'
  | 'LIMIT' | 'BAD_ID' | 'BAD_PROP' | 'UNKNOWN_PROP' | 'BAD_ACTION' | 'BAD_REVISION' | 'STALE_BASE'
  | 'MISSING_NODE' | 'MISSING_CHILD' | 'MULTI_PARENT' | 'DUPLICATE_CHILD' | 'LEAF_CHILDREN' | 'ORPHAN'
  | 'CYCLE' | 'NO_ROOT' | 'REMOVE_ROOT' | 'SHA_MISMATCH' | 'SHA_REQUIRED' | 'SIGNATURE_REQUIRED' | 'UNTRUSTED_KEY' | 'BAD_SIGNATURE';

export class GenUiAstRejected extends Error {
  readonly code: GenUiRejectCode;
  constructor(code: GenUiRejectCode, detail: string) {
    super(`${code}: ${detail}`);
    this.code = code;
  }
}

export const reject = (code: GenUiRejectCode, detail: string): never => { throw new GenUiAstRejected(code, detail); };

const NODE_ID = /^[A-Za-z0-9_.:-]{1,64}$/;
const PROP_KEY = /^[A-Za-z][A-Za-z0-9_]{0,31}$/;
const ACTION_NAME = /^[a-z][a-z0-9_.-]{0,63}$/;
const EVENTS: ReadonlySet<string> = new Set(['press', 'longPress']);
const MAX_PROP_STRING = 4096;

export const isNodeId = (id: unknown): id is string => typeof id === 'string' && NODE_ID.test(id);
export const checkNodeId = (id: unknown): string => (isNodeId(id) ? id : reject('BAD_ID', JSON.stringify(id)));

/**
 * Per-primitive prop schema. `style` (design tokens such as `$space.md`) and `on` (declarative actions,
 * never code) are accepted everywhere; any other key outside the list is refused, so an AI-written card
 * cannot smuggle fields a renderer might interpret differently on the two platforms.
 */
type PropKind = 'string' | 'number' | 'boolean' | 'text' | 'unit' | 'int';
const COMMON: Record<string, PropKind> = {testId: 'string'};
const PROP_SCHEMA: Record<GenUiType, Record<string, PropKind>> = {
  Box: {},
  Row: {gap: 'number', align: 'string', justify: 'string', wrap: 'boolean'},
  Column: {gap: 'number', align: 'string', justify: 'string'},
  Text: {text: 'string', variant: 'string', tone: 'string', maxLines: 'int'},
  Metric: {label: 'string', value: 'text', unit: 'string', delta: 'text', tone: 'string'},
  Progress: {value: 'unit', label: 'string', tone: 'string'},
  Badge: {text: 'string', tone: 'string'},
  Button: {label: 'string', variant: 'string', disabled: 'boolean'},
  List: {gap: 'number', ordered: 'boolean'},
  Divider: {inset: 'number'},
};

const isPlainObject = (value: unknown): value is {[key: string]: GenUiValue} =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

function checkPropValue(type: GenUiType, key: string, value: GenUiValue): void {
  if (key === 'style') return checkStyle(value);
  if (key === 'on') return checkActions(value);
  const kind = PROP_SCHEMA[type][key] ?? COMMON[key];
  if (!kind) reject('UNKNOWN_PROP', `${type}.${key}`);
  if (value === null) return; // null clears a prop the same way an unset does in the renderer
  const ok = kind === 'string' ? typeof value === 'string' && value.length <= MAX_PROP_STRING
    : kind === 'text' ? (typeof value === 'string' && value.length <= MAX_PROP_STRING) || (typeof value === 'number' && Number.isFinite(value))
    : kind === 'number' ? typeof value === 'number' && Number.isFinite(value)
    : kind === 'int' ? typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= 1000
    : kind === 'unit' ? typeof value === 'number' && value >= 0 && value <= 1
    : typeof value === 'boolean';
  if (!ok) reject('BAD_PROP', `${type}.${key}`);
}

function checkStyle(value: GenUiValue): void {
  if (value === null) return;
  if (!isPlainObject(value)) return reject('BAD_PROP', 'style must be a map');
  const keys = Object.keys(value);
  if (keys.length > GENUI_LIMITS.maxProps) reject('LIMIT', 'style keys');
  for (const key of keys) {
    if (!PROP_KEY.test(key)) reject('BAD_PROP', `style.${key}`);
    const token = value[key];
    const ok = (typeof token === 'string' && token.length <= 64) || (typeof token === 'number' && Number.isFinite(token)) || typeof token === 'boolean';
    if (!ok) reject('BAD_PROP', `style.${key}`);
  }
}

function checkActions(value: GenUiValue): void {
  if (value === null) return;
  if (!isPlainObject(value)) return reject('BAD_ACTION', 'on must be a map');
  for (const event of Object.keys(value)) {
    if (!EVENTS.has(event)) reject('BAD_ACTION', `event ${event}`);
    const binding = value[event];
    if (!isPlainObject(binding)) return reject('BAD_ACTION', `${event} binding`);
    for (const key of Object.keys(binding)) if (key !== 'action' && key !== 'params') reject('BAD_ACTION', `${event}.${key}`);
    if (typeof binding.action !== 'string' || !ACTION_NAME.test(binding.action)) reject('BAD_ACTION', `${event}.action`);
    if (binding.params !== undefined && binding.params !== null && !isPlainObject(binding.params)) reject('BAD_ACTION', `${event}.params`);
  }
}

export function checkProps(type: GenUiType, props: GenUiProps): void {
  const keys = Object.keys(props);
  if (keys.length > GENUI_LIMITS.maxProps) reject('LIMIT', 'too many props');
  for (const key of keys) {
    if (!PROP_KEY.test(key)) reject('BAD_PROP', key);
    checkPropValue(type, key, props[key]);
  }
}

export const isGenUiType = (type: unknown): type is GenUiType => typeof type === 'string' && (GENUI_TYPES as readonly string[]).includes(type);

/** Canonical key order on both sides: UTF-16 code units, which is what JS sort and Kotlin String.compareTo use. */
export const sortedKeys = (map: object): string[] => Object.keys(map).sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));

/** Structural equality over GenUiValue (map key order ignored). */
export function valueEquals(a: GenUiValue | undefined, b: GenUiValue | undefined): boolean {
  if (a === b) return true;
  if (a === null || b === null || a === undefined || b === undefined || typeof a !== 'object' || typeof b !== 'object') return false;
  if (Array.isArray(a)) {
    if (!Array.isArray(b) || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i += 1) if (!valueEquals(a[i], b[i])) return false;
    return true;
  }
  if (Array.isArray(b)) return false;
  const ka = Object.keys(a), kb = Object.keys(b);
  if (ka.length !== kb.length) return false;
  for (const key of ka) if (!(key in b) || !valueEquals(a[key], b[key])) return false;
  return true;
}

export const emptyTree = (): GenUiTree => ({root: null, nodes: {}});
