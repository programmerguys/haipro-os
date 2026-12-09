/**
 * Schema diff compiler: given the tree the native surface already shows and the next tree, emit the
 * smallest op list that turns one into the other, then encode it as one `haipro.genui-ast/1` frame.
 * A one-line text, number or style change compiles to a single PATCH_PROPS of a few dozen bytes; the
 * surface never sees a full tree unless the root changed or the patch would be larger than a snapshot.
 *
 * A node is *stable* when it exists in both trees under the same parent and its parent is stable (the
 * root is stable when both trees share it). Stable nodes are patched in place; everything else is
 * removed at the top of its dead region and re-created, which keeps every op valid for the engine's
 * single-parent rule without move tracking.
 */
import {sortedKeys, valueEquals, type GenUiFrame, type GenUiNode, type GenUiOp, type GenUiProps, type GenUiTree} from './genuiAstProtocol.ts';
import {encodeFrame, type EncodeOptions} from './genuiAstCodec.ts';

const parentsOf = (tree: GenUiTree): Map<string, string> => {
  const parents = new Map<string, string>();
  for (const [id, node] of Object.entries(tree.nodes)) for (const child of node.children) parents.set(child, id);
  return parents;
};

/** Pre-order walk from the root, following children order: the canonical node order on both sides. */
export function preorder(tree: GenUiTree): string[] {
  const out: string[] = [];
  if (tree.root === null || !tree.nodes[tree.root]) return out;
  const stack = [tree.root];
  const seen = new Set<string>();
  while (stack.length) {
    const id = stack.pop() as string;
    if (seen.has(id) || !tree.nodes[id]) continue;
    seen.add(id);
    out.push(id);
    const children = tree.nodes[id].children;
    for (let i = children.length - 1; i >= 0; i -= 1) stack.push(children[i]);
  }
  return out;
}

const upsert = (id: string, node: GenUiNode): GenUiOp => ({op: 'UPSERT_NODE', id, type: node.type, props: node.props, children: node.children});

/** Full snapshot: SET_ROOT + every reachable node in pre-order. */
export function snapshotOps(tree: GenUiTree): GenUiOp[] {
  if (tree.root === null) return [];
  return [{op: 'SET_ROOT', id: tree.root}, ...preorder(tree).map((id) => upsert(id, tree.nodes[id]))];
}

function propsDelta(before: GenUiProps, after: GenUiProps): {set: GenUiProps; unset: string[]} | null {
  const set: GenUiProps = {};
  const unset: string[] = [];
  for (const key of sortedKeys(after)) if (!(key in before) || !valueEquals(before[key], after[key])) set[key] = after[key];
  for (const key of sortedKeys(before)) if (!(key in after)) unset.push(key);
  return Object.keys(set).length || unset.length ? {set, unset} : null;
}

const sameList = (a: string[], b: string[]) => a.length === b.length && a.every((value, i) => value === b[i]);

/** Minimal op list from `prev` to `next`; `null` means a snapshot is required (no previous root or a new root). */
export function diffOps(prev: GenUiTree, next: GenUiTree): GenUiOp[] | null {
  if (prev.root === null || next.root === null || prev.root !== next.root || !prev.nodes[prev.root]) return null;
  const prevParents = parentsOf(prev), nextParents = parentsOf(next);
  const order = preorder(next);
  const stable = new Set<string>();
  for (const id of order) {
    if (!prev.nodes[id]) continue;
    if (id === next.root) { stable.add(id); continue; }
    const parent = nextParents.get(id);
    if (parent !== undefined && prevParents.get(id) === parent && stable.has(parent)) stable.add(id);
  }
  const ops: GenUiOp[] = [];
  const removed = new Set<string>();
  // 1. Remove the top of every dead region (its stable parent loses the child in the same op).
  for (const id of preorder(prev)) {
    if (stable.has(id)) continue;
    removed.add(id);
    const parent = prevParents.get(id);
    if (parent !== undefined && stable.has(parent)) ops.push({op: 'REMOVE_NODE', id});
  }
  // 2. Create every non-stable node of the next tree, parents first.
  for (const id of order) if (!stable.has(id)) ops.push(upsert(id, next.nodes[id]));
  // 3. Patch stable nodes in place.
  for (const id of order) {
    if (!stable.has(id)) continue;
    const before = prev.nodes[id], after = next.nodes[id];
    if (before.type !== after.type) { ops.push(upsert(id, after)); continue; }
    const delta = propsDelta(before.props, after.props);
    if (delta) ops.push({op: 'PATCH_PROPS', id, set: delta.set, unset: delta.unset});
    const remaining = before.children.filter((child) => !removed.has(child));
    if (!sameList(remaining, after.children)) ops.push({op: 'REORDER_CHILDREN', id, children: after.children});
  }
  return ops;
}

export interface CompiledFrame {bytes: Uint8Array; frame: GenUiFrame; snapshot: boolean}

/**
 * Compiles the frame that moves the surface from (`prev`, `revision`) to `next` at `revision + 1`.
 * Falls back to a snapshot when diffing is impossible or not smaller. Returns null when nothing changed.
 */
export function compileFrame(prev: GenUiTree, revision: number, next: GenUiTree, options: EncodeOptions = {}): CompiledFrame | null {
  const target = revision + 1;
  const ops = diffOps(prev, next);
  if (ops !== null && ops.length === 0) return null;
  const snapshot = (): CompiledFrame => {
    const frame = {base: 0, target, ops: snapshotOps(next)};
    return {frame, bytes: encodeFrame(frame, options), snapshot: true};
  };
  if (ops === null) return snapshot();
  const frame = {base: revision, target, ops};
  const bytes = encodeFrame(frame, options);
  if (ops.length > 1) {
    const full = snapshot();
    if (full.bytes.length <= bytes.length) return full;
  }
  return {frame, bytes, snapshot: false};
}

/**
 * Adapter from a json-render style spec (`{root, elements: {id: {type, props, children, on}}}`) whose
 * element types are L1 primitives. `on` moves into props, where the wire format keeps action bindings.
 */
export function treeFromSpec(spec: {root: string; elements: Record<string, {type: string; props?: Record<string, unknown>; children?: string[]; on?: Record<string, unknown>}>}): GenUiTree {
  const nodes: GenUiTree['nodes'] = {};
  for (const [id, element] of Object.entries(spec.elements)) {
    const props = {...(element.props ?? {})} as GenUiProps;
    if (element.on) props.on = element.on as GenUiProps;
    nodes[id] = {type: element.type as GenUiNode['type'], props, children: [...(element.children ?? [])]};
  }
  return {root: spec.root, nodes};
}
