// SPDX-License-Identifier: Apache-2.0
/**
 * Where the chat's edge blur (src/native/EdgeBlur.tsx, Android's EdgeBlurView) ramps, as dp from the chat's top. The
 * top zone is sharp at `topSharp` and fully blurred and faded at `topFull` above it; the bottom zone is sharp at
 * `bottomSharp` and full at `bottomFull` below it; a negative sharp edge turns a zone off. Pure, so node tests pin it.
 *
 * A zone must have length. The shader ramps `(y − sharp) / (full − sharp)`: with `full == sharp` that divides by zero
 * and everything past the sharp edge counts as fully faded. That is what the Fusion −1 page's bare chat did (its top
 * zone was 6 → 6 dp), and on the Pixel 9 only the top 6 dp of the conversation showed under the tabs, the rest of the
 * list blank. On web, and in node tests of the page, EdgeBlur is a plain View, so only a device saw it.
 */

/** Below this length (dp) a zone is turned off rather than drawn as a hard edge. */
export const MIN_ZONE = 1;

export interface ChatEdgeZoneInput {
  /** Where the conversation starts: under the title row (or the bare chat's `topInset`), and the Task row. */
  contentTop: number;
  /** The Task row shows under the title row. */
  stripShown: boolean;
  /** `bare` chrome (the Fusion −1 page): no title row; the chat's own top edge is the top of its rectangle. */
  bareChrome: boolean;
  /** The safe-area top (the status bar) the full chat fades into. */
  insetTop: number;
  /** The composer's top edge, and the host's bottom above the keyboard. */
  composerTop: number;
  hostBottom: number;
}

export interface ChatEdgeZones {topSharp: number; topFull: number; bottomSharp: number; bottomFull: number}

export function chatEdgeZones({contentTop, stripShown, bareChrome, insetTop, composerTop, hostBottom}: ChatEdgeZoneInput): ChatEdgeZones {
  // The full chat fades into the status bar, under the Task row into the row's lower part; the bare chat fades into
  // its own top edge, which is the page's gap under the tabs.
  const topSharp = contentTop + (stripShown ? 12 : 0);
  const topFull = stripShown ? contentTop - 8 : bareChrome ? 0 : insetTop;
  const top = topSharp - topFull >= MIN_ZONE ? {topSharp, topFull} : {topSharp: -1, topFull: 0};
  const bottom = hostBottom - composerTop >= MIN_ZONE ? {bottomSharp: composerTop, bottomFull: hostBottom} : {bottomSharp: -1, bottomFull: 0};
  return {...top, ...bottom};
}
