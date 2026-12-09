/**
 * Geometry of the chat on Taku Home's -1 page. The embedded window covers the whole screen, edge to
 * edge, top and bottom (Home fades its AI entry out under this page instead of reserving a strip of
 * it), and has no system insets of its own. So the chat keeps its title row clear of the status bar
 * itself, and its composer clear of the navigation bar: Home measures the bar against the surface and
 * hands it over as the initial prop `navigationBarBottom` (dp). The keyboard is not here: while it
 * shows, the embedding root is padded by the keyboard's part above that bar
 * (Viewport.rootPaddingPx), so bar + padding is exactly the keyboard and the composer sits right on
 * it, the same 16 dp float the conversation Activity keeps above the bar or the keyboard. Pure, so
 * node tests pin it.
 */
export interface MinusOneInsets {top: number; right: number; bottom: number; left: number}

/** Used when Android reports no status bar height (the window is not attached yet, off-device). */
export const FALLBACK_STATUS_BAR = 32;
/** Breathing room under the status bar, matching the placeholder this page used to show. */
export const TOP_GAP = 12;
/**
 * Extra room under the composer beyond the navigation bar. None: the composer's own 16 dp float above
 * the bar matches the conversation Activity (`insets.bottom + 16`), leaving the chat its whole height.
 */
export const BOTTOM_GAP = 0;

const finitePositive = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value) && value > 0;

export function minusOneInsets(statusBarHeight: number | null | undefined, navigationBarBottom?: number | null): MinusOneInsets {
  const bar = finitePositive(statusBarHeight) ? statusBarHeight : FALLBACK_STATUS_BAR;
  const nav = finitePositive(navigationBarBottom) ? navigationBarBottom : 0;
  return {top: Math.round(bar + TOP_GAP), right: 0, bottom: Math.round(nav + BOTTOM_GAP), left: 0};
}
