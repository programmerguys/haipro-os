/**
 * Live subpages (动态活体副屏): whole pages an agent adds beside the live desktop's icon page, reached by one swipe
 * left or right, without moving a single icon of the stock desktop. They are what the retired Panel was for (a
 * board for a flight, a focus session, a morning brief) as ordinary hot-cut React pages.
 *
 * This file is the pure half (no React Native import, so the node tests load it): what a subpage declares and how
 * the registry (./registry.ts) becomes the pager's page order. An empty registry is the stock desktop, exactly: one
 * page, no pager (LiveHomeRoot renders the desktop as it always did).
 */
import type {ComponentType} from 'react';
import type {Language} from '../../i18n';

/** Where a subpage sits: left of the icon page (`before`, swipe right to reach it) or right of it (`after`). */
export type SubpagePlacement = 'before' | 'after';

/** What every subpage component is given. Sizes in dp. */
export interface LiveSubpageProps {
  /** The page's size (the whole desktop window). */
  width: number;
  height: number;
  /** The status bar's and the bottom entry strip's room, as the desktop's own grid gets them. */
  topInset: number;
  bottomInset: number;
  language: Language;
  /** True while this page is the one on screen (pause timers and animations when false). */
  active: boolean;
}

/** One registered subpage (registry.ts). */
export interface LiveSubpage {
  /** Stable id, `[a-z][a-z0-9-]{0,39}`: the page's key, and how the agent names it again to change or remove it. */
  id: string;
  /** Short human name (accessibility label, and the line its fallback card shows when it fails). */
  title: string;
  placement: SubpagePlacement;
  component: ComponentType<LiveSubpageProps>;
}

/** A page of the pager: a subpage, or the stock desktop itself. */
export type PagerPage = {kind: 'subpage'; subpage: LiveSubpage} | {kind: 'desktop'};

/** The pager's pages, left to right, and where the desktop is among them. */
export interface PageOrder {
  pages: readonly PagerPage[];
  desktopIndex: number;
  /** Registry entries left out, with why (logged once; never a crash). */
  skipped: readonly {id: string; reason: string}[];
}

export const SUBPAGE_ID = /^[a-z][a-z0-9-]{0,39}$/;
/** At most this many subpages on each side: more is a registry mistake, not a desktop. */
export const MAX_PER_SIDE = 4;

/**
 * The page order for a registry: every valid `before` subpage in registry order, the desktop, then every valid
 * `after` subpage in registry order. A bad entry (bad id, repeated id, unknown placement, no component, over the
 * limit) is skipped, never thrown: a typo in the registry must not cost the user their desktop.
 */
export function arrangeSubpages(registry: readonly LiveSubpage[] | null | undefined): PageOrder {
  const before: PagerPage[] = [];
  const after: PagerPage[] = [];
  const skipped: {id: string; reason: string}[] = [];
  const seen = new Set<string>();
  for (const entry of Array.isArray(registry) ? registry : []) {
    if (typeof entry !== 'object' || entry === null) { skipped.push({id: String(entry), reason: 'not an entry'}); continue; }
    const id = typeof entry.id === 'string' ? entry.id : '';
    if (!SUBPAGE_ID.test(id)) { skipped.push({id: String(entry.id), reason: 'bad id'}); continue; }
    if (seen.has(id)) { skipped.push({id, reason: 'duplicate id'}); continue; }
    if (entry.placement !== 'before' && entry.placement !== 'after') { skipped.push({id, reason: 'placement must be before or after'}); continue; }
    if (typeof entry.component !== 'function' && (typeof entry.component !== 'object' || entry.component === null)) {
      skipped.push({id, reason: 'no component'});
      continue;
    }
    const side = entry.placement === 'before' ? before : after;
    if (side.length >= MAX_PER_SIDE) { skipped.push({id, reason: `more than ${MAX_PER_SIDE} ${entry.placement}`}); continue; }
    seen.add(id);
    side.push({kind: 'subpage', subpage: entry});
  }
  return {pages: [...before, {kind: 'desktop'}, ...after], desktopIndex: before.length, skipped};
}

/** True when the registry adds nothing: the desktop renders alone, exactly as the stock one. */
export function desktopOnly(order: PageOrder): boolean {
  return order.pages.length === 1;
}

/** The page index a horizontal offset settles on (rounded, clamped to the pages). */
export function pageAt(offsetX: number, pageWidth: number, pageCount: number): number {
  if (!(pageWidth > 0) || pageCount <= 0 || !Number.isFinite(offsetX)) return 0;
  return Math.max(0, Math.min(pageCount - 1, Math.round(offsetX / pageWidth)));
}

/** The React key of a page. */
export function pageKey(page: PagerPage): string {
  return page.kind === 'desktop' ? 'desktop' : `subpage:${page.subpage.id}`;
}
