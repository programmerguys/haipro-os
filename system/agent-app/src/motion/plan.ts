/**
 * One measured scene, in a common coordinate space. The host supplies scope
 * (principal, data owner and authorization epoch), identity and visibility.
 * id identifies a projection, never its code version or array position.
 * visual describes rendered content only. Omit field for an object's root.
 */
export type MotionNode = Readonly<{
  id: string; scope: string; objectId: string; surface: string; field?: string;
  x: number; y: number; width: number; height: number;
  visual?: string | number; sensitive?: boolean;
}>;

/** A program may suggest new field associations and pacing, never authority. */
export type MotionIntent = Readonly<{
  links?: readonly Readonly<{from: string; to: string}>[];
  focus?: string;
  layoutMs?: number;
}>;

export type MotionOptions = MotionIntent & Readonly<{
  reduced?: boolean;
  /** Host only. It must validate both current leases and coordinate space. */
  allowTransfer?: (from: MotionNode, to: MotionNode) => boolean;
}>;

export type MotionStep = {
  id: string;
  fromIds: string[];
  kind: 'keep' | 'move' | 'resize' | 'replace' | 'insert' | 'remove' | 'split' | 'merge' | 'transfer' | 'immediate';
  reason: 'id' | 'field' | 'link' | 'new' | 'removed' | 'ambiguous' | 'invalid' | 'protected' | 'denied' | 'reduced' | 'unrelated';
  /** Starting transform on the NEW node about its center. Never retain old pixels or handlers. */
  dx: number; dy: number; scaleX: number; scaleY: number;
  fade: boolean; durationMs: number; primary: boolean;
};

function group<T>(items: readonly T[], key: (item: T) => string): Map<string, T[]> {
  const index = new Map<string, T[]>();
  for (const item of items) {
    const k = key(item), bucket = index.get(k);
    if (bucket) bucket.push(item);
    else index.set(k, [item]);
  }
  return index;
}

const role = (n: MotionNode) => JSON.stringify([n.scope, n.objectId, n.field]);
const valid = (n: MotionNode) =>
  [n.id, n.scope, n.objectId, n.surface, n.field ?? 'root'].every(s => typeof s === 'string' && s.trim()) &&
  [n.x, n.y, n.width, n.height].every(Number.isFinite) && n.width > 0 && n.height > 0;

function stationary(id: string, kind: MotionStep['kind'], reason: MotionStep['reason']): MotionStep {
  const fade = kind === 'insert' || kind === 'replace';
  return {id, kind, reason, fromIds: [], dx: 0, dy: 0, scaleX: 1, scaleY: 1, fade, durationMs: fade ? 160 : 0, primary: false};
}

/** For a merge, the starting rectangle covers all participating fields. */
function transform(sources: readonly MotionNode[], target: MotionNode) {
  let left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
  for (const node of sources) {
    left = Math.min(left, node.x);
    top = Math.min(top, node.y);
    right = Math.max(right, node.x + node.width);
    bottom = Math.max(bottom, node.y + node.height);
  }
  const width = right - left, height = bottom - top;
  const dx = left - target.x + (width - target.width) / 2;
  const dy = top - target.y + (height - target.height) / 2;
  const scaleX = width / target.width, scaleY = height / target.height;
  if (![dx, dy, scaleX, scaleY].every(Number.isFinite) || scaleX <= 0 || scaleY <= 0) return null;
  // Ignore subpixel layout noise while preserving real changes to either edge.
  return {
    dx: Math.abs(dx) < 0.25 ? 0 : dx, dy: Math.abs(dy) < 0.25 ? 0 : dy,
    scaleX: Math.abs(width - target.width) < 0.5 ? 1 : scaleX,
    scaleY: Math.abs(height - target.height) < 0.5 ? 1 : scaleY,
  };
}

/**
 * One step per destination in scene order, followed by immediate removals of
 * unpaired sources. Pass actual on-screen bounds again when retargeting.
 * No text, proximity or array-index heuristics. Matching is linear in nodes
 * and declared links. Many-to-many associations have no unique geometry.
 */
export function planMotion(before: readonly MotionNode[], after: readonly MotionNode[], options: MotionOptions = {}): MotionStep[] {
  const old = group(before, n => n.id), next = group(after, n => n.id);
  const oldFields = group(before, role), newFields = group(after, role);
  const links = options.links ?? [];
  const incoming = group(links, edge => edge.to), outgoing = group(links, edge => edge.from);
  const requested = options.layoutMs ?? 240;
  const layoutMs = Number.isFinite(requested) ? Math.round(Math.min(350, Math.max(120, requested))) : 240;

  function resolve(to: MotionNode): MotionStep {
    const id = to.id, same = old.get(id);
    const skip = (reason: MotionStep['reason']) => stationary(id, 'immediate', reason);
    if (options.reduced) return skip('reduced');
    if (!valid(to)) return skip('invalid');
    if (next.get(id)!.length !== 1 || (same && same.length !== 1)) return skip('ambiguous');
    if (to.sensitive || same?.[0].sensitive) return skip('protected');
    if (same && same[0].scope !== to.scope) return skip('denied');

    let reason: MotionStep['reason'];
    let sources: MotionNode[];
    const declared = incoming.get(id);
    if (declared) {
      reason = 'link';
      sources = [];
      for (const edge of declared) {
        const candidates = old.get(edge.from);
        if (candidates?.length !== 1) return skip('ambiguous');
        if (declared.length > 1 && outgoing.get(edge.from)!.length > 1) return skip('ambiguous');
        sources.push(candidates[0]);
      }
    } else if (same) {
      if (role(same[0]) !== role(to)) return stationary(id, 'replace', 'unrelated');
      reason = 'id';
      sources = same;
    } else {
      const candidates = oldFields.get(role(to));
      if (!candidates) return stationary(id, 'insert', 'new');
      if (candidates.length !== 1 || old.get(candidates[0].id)?.length !== 1 || newFields.get(role(to))!.length !== 1 ||
          outgoing.has(candidates[0].id) || next.has(candidates[0].id)) return skip('ambiguous');
      reason = 'field';
      sources = candidates;
    }

    for (const from of sources) {
      if (!valid(from)) return skip('invalid');
      if (from.sensitive) return skip('protected');
      if (from.scope !== to.scope || from.objectId !== to.objectId) return skip('denied');
      if (from.surface !== to.surface) {
        try {
          if (options.allowTransfer?.(from, to) !== true) return skip('denied');
        } catch {
          return skip('denied');
        }
      }
    }
    const delta = transform(sources, to);
    if (!delta) return skip('invalid');
    const source = sources[0], merge = sources.length > 1;
    const split = !!declared && (outgoing.get(source.id)?.length ?? 0) > 1;
    const fade = merge || split || source.visual !== to.visual || source.field !== to.field;
    const kind = merge ? 'merge' : split ? 'split' : source.surface !== to.surface ? 'transfer' :
      delta.scaleX !== 1 || delta.scaleY !== 1 ? 'resize' : delta.dx || delta.dy ? 'move' : fade ? 'replace' : 'keep';
    const durationMs = kind === 'keep' ? 0 : kind === 'replace' ? 160 : layoutMs;
    return {id, fromIds: sources.map(n => n.id), kind, reason, ...delta, fade, durationMs, primary: false};
  }

  const steps = after.map(resolve);
  // A split is one relation. Don't leave a phantom split on a surviving
  // branch if another was removed, ambiguous, or denied by the host.
  if (links.length) {
    const linked = new Set(steps.filter(s => s.reason === 'link').map(s => s.id));
    const incomplete = new Set(links.filter(edge => !linked.has(edge.to)).map(edge => edge.from));
    steps.forEach((step, index) => {
      if (step.kind === 'split' && incomplete.has(step.fromIds[0])) {
        steps[index] = stationary(step.id, 'immediate', 'ambiguous');
      }
    });
  }
  const used = new Set(steps.flatMap(step => step.fromIds));
  for (const {id} of before) {
    if (!next.has(id) && !used.has(id)) steps.push(stationary(id, 'remove', 'removed'));
  }
  const moving = steps.filter(step => step.durationMs > 0);
  const lead = moving.find(s => s.id === options.focus) ?? moving.find(s => s.reason === 'link') ??
    moving.find(s => s.fade) ?? moving[0];
  if (lead) lead.primary = true;
  return steps;
}
