import {planMotion, type MotionNode} from '../motion/plan.ts';

/** Without an explicit quantity, only unambiguous measurement units justify a trend.
 * Keep the compatibility set aligned with NativeFeedPage.FeedMetric. */
const measuredUnits = new Set(['%', '℃', '°C', '°F', 'kg', 'km', 'min', 'ms', '秒', '分钟', '小时', '公里', '千米', '步']);
const scalar = /^([+-]?\d+(?:\.\d+)?)\s*([^\s\d.,:/+\-]*)$/u;

export function valueDirection(previous: string, next: string, quantityId?: string): -1 | 0 | 1 {
  const a = scalar.exec(previous), b = scalar.exec(next);
  if (!a || !b || a[2] !== b[2] || a[2] === '号') return 0;
  if (!quantityId && !measuredUnits.has(a[2])) return 0;
  const before = Number(a[1]), after = Number(b[1]);
  if (!Number.isFinite(before) || !Number.isFinite(after)) return 0;
  return after > before ? 1 : after < before ? -1 : 0;
}

export type RowPosition = {y: number; height: number};

/**
 * Compensate a permutation *before* Fabric commits the new order. onLayout is too late to
 * start the transition. Use the actual old positions, including the expanded row's height.
 * First layout, missing rows, insert/delete, and already ordered frames need no translation.
 */
export function rowOffsets(ids: readonly string[], frames: ReadonlyMap<string, RowPosition>): number[] {
  if (frames.size !== ids.length || ids.length < 2) return [];
  const rects: RowPosition[] = [];
  for (const id of ids) {
    const rect = frames.get(id);
    if (!rect || !Number.isFinite(rect.y) || !Number.isFinite(rect.height) || rect.height <= 0) return [];
    rects.push(rect);
  }
  if (rects.every((r, i) => i === 0 || r.y >= rects[i - 1].y)) return [];
  const sorted = [...rects].sort((a, b) => a.y - b.y);
  // One-dimensional projection. A placement-only change has no width or visual diff.
  const before: MotionNode[] = [], after: MotionNode[] = [];
  let target = sorted[0].y;
  for (let i = 0; i < rects.length; i++) {
    const gap = i ? sorted[i].y - sorted[i - 1].y - sorted[i - 1].height : 0;
    if (gap < -0.5) return []; // a partial, inconsistent layout pass
    target += gap;
    const node = {id: ids[i], objectId: ids[i], scope: 'feed', surface: 'row', x: 0, width: 1, ...rects[i]};
    before.push(node);
    after.push({...node, y: target});
    target += rects[i].height;
  }
  return planMotion(before, after).map(step => Math.abs(step.dy) < 0.5 ? 0 : step.dy);
}
