/**
 * Reference patch engine (same rules as Kotlin's GenUiPatchEngine) and the render bridge that ships
 * compiled frames to the native surface. The engine applies a frame atomically: every op runs on a
 * working copy, tree invariants are checked only for what the frame touched, and any violation throws
 * before anything is published.
 */
import {
  CONTAINER_TYPES, GENUI_LIMITS, checkProps, emptyTree, reject,
  type GenUiFrame, type GenUiNode, type GenUiTree,
} from './genuiAstProtocol.ts';
import {compileFrame, type CompiledFrame} from './genuiAstCompiler.ts';
import {encodeFrame, type EncodeOptions} from './genuiAstCodec.ts';
import {toBase64} from './genuiBytes.ts';

export interface AppliedTree {tree: GenUiTree; revision: number}

/**
 * Applies a decoded frame to `tree` at `revision`. A frame that starts with SET_ROOT is a snapshot and
 * ignores the base; any other frame must be based on exactly the current revision (else STALE_BASE, and
 * the sender resyncs with a snapshot).
 */
export function applyFrame(tree: GenUiTree, revision: number, frame: GenUiFrame): AppliedTree {
  const snapshot = frame.ops[0]?.op === 'SET_ROOT';
  if (!snapshot && frame.base !== revision) reject('STALE_BASE', `frame base ${frame.base} != revision ${revision}`);
  if (frame.target <= revision && !snapshot) reject('BAD_REVISION', 'target does not advance');
  let root = tree.root;
  const nodes = new Map<string, GenUiNode>(Object.entries(tree.nodes));
  const parents = new Map<string, string>();
  for (const [id, node] of nodes) for (const child of node.children) parents.set(child, id);
  const structural = new Set<string>(), attached = new Set<string>(), detached = new Set<string>();

  const setChildren = (id: string, before: string[], after: string[]) => {
    if (after.length > GENUI_LIMITS.maxChildren) reject('LIMIT', 'too many children');
    const next = new Set(after);
    if (next.size !== after.length) reject('DUPLICATE_CHILD', id);
    // A child dropped again in the same frame is no longer "newly attached" (its depth check would
    // otherwise look up a parent it no longer has).
    for (const child of before) if (!next.has(child) && parents.get(child) === id) { parents.delete(child); attached.delete(child); detached.add(child); }
    for (const child of after) {
      const owner = parents.get(child);
      if (owner === undefined) { parents.set(child, id); attached.add(child); detached.delete(child); }
      else if (owner !== id) reject('MULTI_PARENT', `${child} already belongs to ${owner}`);
    }
    structural.add(id);
  };

  frame.ops.forEach((op, index) => {
    switch (op.op) {
      case 'SET_ROOT':
        if (index !== 0) reject('BAD_OP', 'SET_ROOT must be the first op');
        nodes.clear(); parents.clear();
        root = op.id;
        break;
      case 'UPSERT_NODE': {
        checkProps(op.type, op.props);
        const old = nodes.get(op.id);
        if (!old && op.id !== root && !parents.has(op.id)) detached.add(op.id);
        setChildren(op.id, old?.children ?? [], op.children);
        nodes.set(op.id, {type: op.type, props: {...op.props}, children: [...op.children]});
        break;
      }
      case 'PATCH_PROPS': {
        const old = nodes.get(op.id) ?? reject('MISSING_NODE', op.id);
        const props = {...old.props, ...op.set};
        for (const key of op.unset) delete props[key];
        checkProps(old.type, op.set);
        if (Object.keys(props).length > GENUI_LIMITS.maxProps) reject('LIMIT', 'too many props');
        nodes.set(op.id, {...old, props});
        break;
      }
      case 'REORDER_CHILDREN': {
        const old = nodes.get(op.id) ?? reject('MISSING_NODE', op.id);
        setChildren(op.id, old.children, op.children);
        nodes.set(op.id, {...old, children: [...op.children]});
        break;
      }
      case 'REMOVE_NODE': {
        if (!nodes.has(op.id)) reject('MISSING_NODE', op.id);
        if (op.id === root) reject('REMOVE_ROOT', op.id);
        const parent = parents.get(op.id);
        if (parent !== undefined) {
          const owner = nodes.get(parent);
          if (owner) nodes.set(parent, {...owner, children: owner.children.filter((c) => c !== op.id)});
          parents.delete(op.id);
        }
        const stack = [op.id];
        while (stack.length) {
          const id = stack.pop() as string;
          const node = nodes.get(id);
          if (!node) continue;
          nodes.delete(id); detached.delete(id); structural.delete(id); attached.delete(id);
          for (const child of node.children) if (parents.get(child) === id) { parents.delete(child); stack.push(child); }
        }
        break;
      }
    }
  });

  if (root === null || !nodes.has(root)) reject('NO_ROOT', String(root));
  if (parents.has(root as string)) reject('CYCLE', 'root has a parent');
  if (nodes.size > GENUI_LIMITS.maxNodes) reject('LIMIT', 'too many nodes');
  // Walks up at most maxDepth parents: O(1) per touched node, and it is what catches cycles and islands.
  const depthOf = (id: string): number => {
    const path = [id];
    for (let at = id; at !== root;) {
      const up = parents.get(at);
      if (up === undefined) return reject('ORPHAN', at);
      if (path.includes(up)) reject('CYCLE', id);
      path.push(up);
      if (path.length > GENUI_LIMITS.maxDepth) reject('TOO_DEEP', id);
      at = up;
    }
    return path.length;
  };
  for (const id of structural) {
    const node = nodes.get(id);
    if (!node) continue;
    if (node.children.length && !CONTAINER_TYPES.has(node.type)) reject('LEAF_CHILDREN', id);
    for (const child of node.children) if (!nodes.has(child)) reject('MISSING_CHILD', `${id} -> ${child}`);
  }
  for (const id of detached) if (nodes.has(id) && id !== root && !parents.has(id)) reject('ORPHAN', id);
  for (const id of attached) {
    if (!nodes.has(id)) continue;
    const parent = parents.get(id);
    if (parent === undefined) return reject('ORPHAN', id);
    const budget = GENUI_LIMITS.maxDepth - depthOf(parent);
    if (subtreeHeight(nodes, id, budget) > budget) reject('TOO_DEEP', id);
  }
  for (const id of structural) if (nodes.has(id)) depthOf(id);
  const out: {[id: string]: GenUiNode} = {};
  for (const [id, node] of nodes) out[id] = node;
  return {tree: {root, nodes: out}, revision: frame.target};
}

/** Height of the subtree at `id` (a leaf is 1); stops counting once it passes `budget`, which also ends cycles. */
function subtreeHeight(nodes: Map<string, GenUiNode>, id: string, budget: number): number {
  if (budget <= 0) return 1;
  let best = 0;
  for (const child of nodes.get(id)?.children ?? []) {
    best = Math.max(best, subtreeHeight(nodes, child, budget - 1));
    if (best >= budget) break;
  }
  return best + 1;
}

// ---- render bridge -----------------------------------------------------------------------------------

/** Native surface methods (TakuAgent module). Results are JSON strings, like the rest of the module. */
export interface GenUiNative {
  /** Legacy entry: the frame as standard base64 (kept so older callers and APKs keep working). */
  genuiAstCommit?: (surfaceId: string, frameBase64: string) => string;
  /**
   * Binary entry (newer APKs): JSI copies the Uint8Array into a ByteArray once, no base64 on either
   * side. Same trust domain as this bundle, so frames sent here may omit the SHA-256 trailer.
   */
  genuiAstCommitBytes?: (surfaceId: string, frame: Uint8Array) => string;
  genuiAstReset?: (surfaceId: string) => string;
}

export interface GenUiCommitResult {
  ok: boolean;
  code?: string;
  revision?: number;
  /** Native decode + verify + apply (Commit), microseconds. */
  commitUs?: number;
  bytes: number;
  snapshot: boolean;
}

export interface GenUiAstBridge {
  /** Diffs `next` against what the surface shows and commits the patch; null when the native module is absent. */
  render(next: GenUiTree, advanceOnNoop?: boolean): GenUiCommitResult | null;
  /** Forgets the shown tree (and clears the native surface), so the next render sends a snapshot. */
  reset(): void;
  readonly revision: number;
}

const parseResult = (text: unknown): {ok: boolean; code?: string; revision?: number; commitUs?: number} => {
  try {
    const value = typeof text === 'string' ? JSON.parse(text) : null;
    return value && typeof value === 'object' ? value : {ok: false, code: 'NATIVE_RESULT'};
  } catch {
    return {ok: false, code: 'NATIVE_RESULT'};
  }
};

/**
 * JS side of the L1 lane: no bundle, no Hermes compile, no React reconciliation of the card body. Each
 * render compiles a binary patch and hands it to the native surface, which applies it off the JS
 * thread's critical path and updates only the affected Views. Trees passed in are treated as immutable.
 */
export function createGenUiAstBridge(native: GenUiNative | null | undefined, surfaceId: string, options: EncodeOptions = {}): GenUiAstBridge {
  let shown: GenUiTree = emptyTree();
  let revision = 0;
  // The transport is chosen per render and decides the encoding: the binary entry accepts in-process
  // frames without the SHA-256 trailer (the pure-JS digest is most of the encode cost of a snapshot),
  // the base64 entry still requires it. An explicit `sha256` or a signer in `options` always wins.
  const binary = () => typeof native?.genuiAstCommitBytes === 'function';
  const encodeOptions = (): EncodeOptions =>
    binary() && options.sha256 === undefined && !options.sign ? {...options, sha256: false} : options;
  const send = (compiled: CompiledFrame, useBinary: boolean): GenUiCommitResult => {
    let raw: unknown;
    try {
      raw = useBinary
        ? native?.genuiAstCommitBytes?.(surfaceId, compiled.bytes)
        : native?.genuiAstCommit?.(surfaceId, toBase64(compiled.bytes));
    } catch {
      return {ok: false, code: 'NATIVE_ERROR', bytes: compiled.bytes.length, snapshot: compiled.snapshot};
    }
    const result = parseResult(raw);
    return {...result, ok: result.ok === true, bytes: compiled.bytes.length, snapshot: compiled.snapshot};
  };
  return {
    get revision() { return revision; },
    render(next, advanceOnNoop = false) {
      const useBinary = binary();
      if (!useBinary && !native?.genuiAstCommit) return null;
      const encoding = encodeOptions();
      let compiled = compileFrame(shown, revision, next, encoding);
      if (!compiled) {
        if (!advanceOnNoop) return {ok: true, revision, bytes: 0, snapshot: false};
        // A new object version may project to the same pixels. Retire old action tokens without
        // replacing any Views. A lost base follows the usual single full-snapshot retry below.
        const frame = {base: revision, target: revision + 1, ops: []};
        compiled = {frame, snapshot: false, bytes: encodeFrame(frame, encoding)};
      }
      let result = send(compiled, useBinary);
      // The native surface lost its tree (recreated view, process restart): resync with one snapshot.
      if (!result.ok && result.code === 'STALE_BASE' && !compiled.snapshot) {
        const full = compileFrame(emptyTree(), revision, next, encoding);
        if (full) result = send(full, useBinary);
      }
      if (result.ok) { shown = next; revision = result.revision ?? revision + 1; }
      return result;
    },
    reset() {
      shown = emptyTree();
      revision = 0;
      try { native?.genuiAstReset?.(surfaceId); } catch { /* surface already gone */ }
    },
  };
}
