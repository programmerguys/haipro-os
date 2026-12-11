/**
 * Native card-view values as the app trusts them (the shared state of a chat card's inputs).
 *
 * Parsed from native JSON at the boundary: a client never invents an input value, and an unknown
 * shape fails instead of degrading to a default.
 */
import {list, record} from './session.ts';
import type {Json} from './session.ts';

/** card-view/read and card-view/apply share this canonical shape. */
export interface CardView {matterId: string; uiRevision: number; ui: Json; review: Json[]}
export type CardChange =
  | {kind: 'field'; id: string; value: boolean | number | string | null}
  | {kind: 'selection'; id: string; itemIds: string[]};

const isCounter = (value: unknown): value is number => Number.isSafeInteger(value) && Number(value) >= 0;
const isText = (value: unknown): value is string => typeof value === 'string' && value.length > 0;

export function parseCardView(raw: unknown, matterId?: string): CardView | null {
  const value = record(raw);
  if (!isText(value.matterId) || !isCounter(value.uiRevision) || !value.ui || typeof value.ui !== 'object'
    || matterId !== undefined && value.matterId !== matterId) return null;
  return {matterId: value.matterId, uiRevision: value.uiRevision, ui: record(value.ui),
    review: list(value.review).map(record).filter(entry => Object.keys(entry).length > 0)};
}
