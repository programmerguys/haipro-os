// SPDX-License-Identifier: Apache-2.0
/** Geometry in device-independent points. No native imports or shared mutable state. */
export function fraction(value: number, max = 1) {
  return Number.isFinite(value) && Number.isFinite(max) && max > 0
    ? Math.max(0, Math.min(1, value / max)) : 0;
}

export function barHeights(values: readonly number[], height: number) {
  const peak = values.reduce((top, n) => Number.isFinite(n) ? Math.max(top, n) : top, 0);
  return values.map(n => fraction(n, peak) * height);
}

/** Mark positions are in data units. Keep each label with its mark when sorting. */
export function rulerStops(max: number, marks?: readonly number[], labels?: readonly string[]) {
  const count = labels?.length || 2;
  const stops = marks ?? Array.from({length: count}, (_, i) => max * (i / Math.max(1, count - 1)));
  const byValue = new Map<number, string>([[0, ''], [max, '']]);
  stops.forEach((n, i) => {
    if (Number.isFinite(n) && n >= 0 && n <= max) byValue.set(n, labels ? labels[i] ?? '' : String(n));
  });
  return [...byValue].sort(([a], [b]) => a - b).map(([n, text]) => ({at: fraction(n, max), text}));
}

type Stop = {at: number; text: string};
type Box = {text: string; left: number; width: number; align: 'left' | 'center' | 'right'};

/** Use real text views for wrapping. Close custom labels move down a line instead of overlapping. */
export function rulerLabels(stops: readonly Stop[], width: number, fontScale: number) {
  const boxes: Box[] = [];
  for (const {at, text} of stops) {
    if (!text) continue;
    let em = 0;
    for (const glyph of text) em += /[0-9]/.test(glyph) ? 0.6 : /[ .:–/-]/.test(glyph) ? 0.35 : 1.05;
    const span = Math.min(width, Math.ceil(em * 12 * fontScale) + 2);
    const x = 2 + at * Math.max(0, width - 4);
    const left = Math.max(0, Math.min(width - span, x - span / 2));
    boxes.push({text, left, width: span, align: left === 0 ? 'left' : left + span === width ? 'right' : 'center'});
  }
  if (!boxes.length) return [];
  if (width <= 0) return [[]]; // Reserve one line until onLayout supplies the available width.
  // End labels are flush with the edges. Let adjacent labels move slightly inward before wrapping.
  const right = boxes[boxes.length - 1];
  const rows: Box[][] = [[]];
  for (const box of boxes) {
    const afterFirst = boxes[0].left + boxes[0].width + 4;
    const beforeLast = right.left - box.width - 4;
    if (box !== boxes[0] && box !== right && afterFirst <= beforeLast) {
      const adjusted = Math.min(beforeLast, Math.max(afterFirst, box.left));
      if (Math.abs(adjusted - box.left) <= 8) box.left = adjusted;
    }
    const row = rows.find(items => {
      const last = items[items.length - 1];
      return !last || box.left >= last.left + last.width + 4;
    });
    if (row) row.push(box);
    else rows.push([box]);
  }
  return rows;
}

/** Keep major marks exact even on an irregular scale. Two batched paths plus the moving cursor. */
export function rulerPaths(stops: readonly Stop[], progress: number, width: number, height: number) {
  const span = Math.max(0, width - 4);
  const cursor = 2 + progress * span;
  let past = '', future = '', last = -Infinity;
  function tick(x: number, scale: number) {
    if (x - last < 3 || Math.abs(x - cursor) < 3.5) return;
    last = x;
    const y = height * (1 - scale) / 2;
    const d = `M${x.toFixed(2)} ${y.toFixed(2)}V${(height - y).toFixed(2)}`;
    if (x < cursor) past += d;
    else future += d;
  }
  for (let i = 1; i < stops.length; i++) {
    const start = stops[i - 1].at * span;
    const length = stops[i].at * span - start;
    const steps = Math.max(1, Math.round(length / 5));
    for (let j = 0; j < steps; j++) {
      tick(2 + start + length * (j / steps), j % 10 === 0 ? 0.76 : j % 5 === 0 ? 0.57 : 0.38);
    }
  }
  tick(2 + span, 0.76);
  return {past, future, cursor};
}

/** Nested three-quarter arcs all start at noon. Leave a clear central aperture. */
export function ringPaths(values: readonly number[], size: number) {
  const center = size / 2;
  const pitch = Math.min(size * 0.15, size * 0.375 / values.length);
  const stroke = pitch * 0.8;
  return values.map((n, i) => {
    const r = size * 0.49 - stroke / 2 - pitch * i;
    function arc(part: number) {
      if (!part) return '';
      const angle = part * 1.5 * Math.PI;
      const x = center + r * Math.sin(angle), y = center - r * Math.cos(angle);
      return `M${center} ${center - r}A${r} ${r} 0 ${angle > Math.PI ? 1 : 0} 1 ${x} ${y}`;
    }
    return {stroke, track: arc(1), fill: arc(fraction(n))};
  });
}

/** The aisle replaces one gutter. Pad a short final row so column widths stay invariant. */
export function gridRows(columns: number, count: number, gap: number, aisleAfter?: number, aisleWidth = gap * 3) {
  if (!Number.isInteger(columns) || !Number.isInteger(count) || columns < 1 || count < 1) return [];
  return Array.from({length: Math.ceil(count / columns)}, (_, row) =>
    Array.from({length: columns}, (_, col) => {
      const index = row * columns + col;
      return {index: index < count ? index : null, inset: col === 0 ? 0 : col === aisleAfter ? aisleWidth : gap};
    }));
}
