/** The bus is a shared JSON channel. Only read plain text and IDs. Never run a publisher's UI or actions. */
/** Keep every row field scalar for the shallow comparison in FeedItem. */
export type Update = Readonly<{
  id: string; app: string; summary: string; label: string; detail: string; value: string;
  objectId: string; motionKey: string; quantityId: string;
  createdAt: number | null; pinned: boolean;
}>;
export type Feed = {updates: Update[]; status: 'ready' | 'loading' | 'error'};
export type FeedAction = 'pin' | 'unpin' | 'remove' | 'restore' | 'retry';

function record(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value);
}

const text = (value: unknown) => typeof value === 'string' ? value.trim() : '';

export function readFeed(raw: unknown): Feed {
  const updates: Update[] = [];
  if (!record(raw) || !Array.isArray(raw.pins) || !Array.isArray(raw.cards)) {
    return {updates, status: raw == null ? 'loading' : 'error'};
  }
  const seen = new Set<string>();
  for (const pinned of [true, false]) {
    for (const item of pinned ? raw.pins : raw.cards) {
      if (!record(item) || typeof item.id !== 'string' || !item.id.trim() || seen.has(item.id)) continue;
      const {id, createdAt} = item;
      const label = text(item.label);
      const summary = text(item.summary) || label;
      if (!summary) continue;
      const app = text(item.app);
      // Legacy mirrors only sent the app name. The repository ID always remains
      // part of the key, even if another topic writer supplies a duplicate source.
      const objectId = typeof item.publisherKey === 'string' && /^[a-f0-9]{32}$/.test(item.publisherKey)
        ? id + ':' + item.publisherKey : JSON.stringify([id, app]);
      const quantityId = typeof item.quantityId === 'string' && /^[A-Za-z0-9._:-]{1,48}$/.test(item.quantityId)
        ? item.quantityId : '';
      const motionKey = typeof item.motionKey === 'string' && /^[a-f0-9]{32}$/.test(item.motionKey) ? item.motionKey : '';
      seen.add(id);
      updates.push({
        id, objectId, motionKey, quantityId, app, label, summary, detail: text(item.detail), value: text(item.value), pinned,
        createdAt: typeof createdAt === 'number' && createdAt > 0 && createdAt <= 8.64e15 ? createdAt : null,
      });
    }
  }
  const malformed = updates.length === 0 && (raw.pins.length > 0 || raw.cards.length > 0);
  return {updates, status: raw.error || malformed ? 'error' : raw.loading ? 'loading' : 'ready'};
}

export function presentation(item: Update, expanded: boolean) {
  const title = item.pinned && item.label ? item.label : item.summary;
  const extra = [...new Set([item.summary, item.detail, expanded ? item.label : ''])]
    .filter(part => part && part !== title && part !== item.value);
  return {title, subtitle: extra.join(' · '), value: item.value === title ? '' : item.value};
}

/** Home has already reserved the bottom entry and navigation bar outside the embedded viewport. */
export function feedTop(statusBar?: number | null): number {
  return Math.max(64, Math.round(statusBar && Number.isFinite(statusBar) ? statusBar : 0) + 16);
}
