// SPDX-License-Identifier: Apache-2.0
/** Inputs and outputs are seconds. Derive progress from an anchor, never count JS ticks. */
export function bounded(seconds: number, duration: number) {
  return Math.max(0, Math.min(Number.isFinite(seconds) ? seconds : 0, Number.isFinite(duration) ? duration : 0));
}

export function clock(seconds: number) {
  const s = Math.floor(Math.max(0, Number.isFinite(seconds) ? seconds : 0));
  const pad = (v: number) => String(v).padStart(2, '0');
  return pad(Math.floor(s / 60)) + ':' + pad(s % 60);
}

export function readElapsed(offset: number, start: number | null, now: number, duration: number) {
  return bounded(offset + (start == null ? 0 : Math.max(0, now - start) / 1000), duration);
}
