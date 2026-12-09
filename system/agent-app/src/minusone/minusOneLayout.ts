/**
 * Geometry of the chat on Taku Home's -1 page. The embedded window covers the whole screen top
 * (Home is edge to edge), so the chat keeps its title row clear of the status bar itself. Its bottom
 * already stops above Home's AI entry, page dots and bottom glass (MinusOneSurfaceShell pads the
 * SurfaceView), and above the keyboard while it shows (ReactEmbeddedSurface.setImeInset), so only a
 * small gap is left there. Pure, so node tests pin it.
 */
export interface MinusOneInsets {top: number; right: number; bottom: number; left: number}

/** Used when Android reports no status bar height (the window is not attached yet, off-device). */
export const FALLBACK_STATUS_BAR = 32;
/** Breathing room under the status bar, matching the placeholder this page used to show. */
export const TOP_GAP = 12;
/** Between the composer's own 16 dp float and the bottom of the surface. */
export const BOTTOM_GAP = 8;

export function minusOneInsets(statusBarHeight: number | null | undefined): MinusOneInsets {
  const bar = typeof statusBarHeight === 'number' && Number.isFinite(statusBarHeight) && statusBarHeight > 0 ? statusBarHeight : FALLBACK_STATUS_BAR;
  return {top: Math.round(bar + TOP_GAP), right: 0, bottom: BOTTOM_GAP, left: 0};
}
