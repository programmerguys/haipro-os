// SPDX-License-Identifier: Apache-2.0
/**
 * Which -1 page MinusOneFeedRoot shows. `classic` (the default, 刘海 2026-12-10) is the conversation alone, exactly the
 * -1 page of #142/#144; `fusion` wraps it in the FM-5 page (run strip and four tabs, src/fusion/page). FM-5 still
 * registers its page, so its code and tests stay live; it only shows when this switch says `fusion`.
 *
 * The switch is JS only (FM-5 has no native part), so flipping it is one hot push of the JS bundle; no APK and no
 * policy table. Pure, no React import, so node tests drive it.
 */
import type {FusionPageComponent} from './fusionPage';

export type MinusOnePageMode = 'classic' | 'fusion';

/** The shipped choice. Change this one line (and push the bundle) to bring the FM-5 page back. */
export const MINUS_ONE_PAGE_MODE: MinusOnePageMode = 'classic';

/** The page to wrap the chat in, or null for the classic chat alone. */
export function minusOnePage(registered: FusionPageComponent | null, mode: MinusOnePageMode = MINUS_ONE_PAGE_MODE): FusionPageComponent | null {
  return mode === 'fusion' ? registered : null;
}
