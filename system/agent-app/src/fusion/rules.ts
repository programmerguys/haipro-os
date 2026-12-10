// SPDX-License-Identifier: Apache-2.0
/**
 * The Settings tab's view model (Fusion contract §3.6): "who may interrupt me" as the broker's `fusion/rules/get`
 * answers it (`haipro.fusion-rules/1`, FusionRulesView.java), and the single changes the tab may ask for through
 * `fusion/rules/set`. Pure logic, no React or Expo import, so node tests drive it.
 *
 * The page never edits a rule's criteria: rules are the owner's, written by telling Taku. It switches a rule on or
 * off, picks one of three presets for everything no rule names, sets the notch's hourly budget and whether long tasks
 * reach the notch. A change shows at once and is sent; when the broker refuses it, the control goes back and one line
 * says why. Every answer replaces the whole model with what the broker holds.
 */

export const RULES_SCHEMA = 'haipro.fusion-rules/1';

/** How the hub files an event (AmbientEventStore.RULE_MODES). */
export type RuleMode = 'wake_agent' | 'inject_only' | 'record' | 'drop';
const MODES = new Set<string>(['wake_agent', 'inject_only', 'record', 'drop']);

/** What happens to everything no rule names: nothing reaches the chat, the important rides along, the important wakes Taku. */
export type RestPreset = 'silent' | 'context' | 'wake';
export const REST_PRESETS: readonly RestPreset[] = ['silent', 'context', 'wake'];

/**
 * A preset is exactly this pair of hub settings (the same table as FusionRulesView.PRESETS, pinned by a test). Any
 * other pair is the owner's own configuration and reads as `custom`.
 */
export const PRESET_CONFIG: Readonly<Record<RestPreset, {defaultMode: RuleMode; priorityThreshold: string}>> = {
  silent: {defaultMode: 'record', priorityThreshold: 'urgent'},
  context: {defaultMode: 'inject_only', priorityThreshold: 'high'},
  wake: {defaultMode: 'wake_agent', priorityThreshold: 'high'},
};

export function presetOf(defaultMode: unknown, priorityThreshold: unknown): RestPreset | 'custom' {
  for (const preset of REST_PRESETS) {
    const pair = PRESET_CONFIG[preset];
    if (pair.defaultMode === defaultMode && pair.priorityThreshold === priorityThreshold) return preset;
  }
  return 'custom';
}

/** The hourly budgets the tab offers; 0 means no limit (fusion.notch.params `hourLimit`). */
export const HOUR_LIMIT_CHOICES: readonly number[] = [1, 2, 3, 5, 0];
export const HOUR_LIMIT_MAX = 12;
/** fusion.notch.params `hourLimit` as shipped, for an answer that carries no budget at all. */
export const DEFAULT_HOUR_LIMIT = 2;

export interface RuleRow {id: string; label: string; enabled: boolean; mode: RuleMode; match: string}

export type BudgetSource = 'settings' | 'notch' | 'default';
const SOURCES = new Set<string>(['settings', 'notch', 'default']);

export interface RulesModel {
  /** False when the phone has no perception hub: the tab then shows no rules and no presets. */
  available: boolean;
  revision: number;
  rules: RuleRow[];
  rest: RestPreset | 'custom';
  /** Today's counts, or null when the broker did not send them. */
  today: {released: number; silenced: number} | null;
  /**
   * `source` says whose number the limit is: `settings` a user setting that can be changed here, `notch` what the
   * notch on this phone uses now (its policy; shown, not changed here), `default` the shipped value on a phone
   * without the notch.
   */
  budget: {hourLimit: number; writable: boolean; source: BudgetSource};
  longTasks: {enabled: boolean; writable: boolean; afterMs: number | null};
  wakeWord: {enabled: boolean; writable: boolean};
}

type Json = Record<string, unknown>;
const isRecord = (v: unknown): v is Json => v !== null && typeof v === 'object' && !Array.isArray(v);
const count = (v: unknown): number | null => typeof v === 'number' && Number.isInteger(v) && v >= 0 ? v : null;
const line = (v: unknown, max: number): string => typeof v === 'string' ? v.replace(/\s+/g, ' ').trim().slice(0, max) : '';

/** The model in a `fusion/rules/get` or `fusion/rules/set` answer, or null when it is not one. Never throws. */
export function parseRules(value: unknown): RulesModel | null {
  if (!isRecord(value) || value.schema !== RULES_SCHEMA) return null;
  const rules: RuleRow[] = [];
  const seen = new Set<string>();
  for (const raw of Array.isArray(value.rules) ? value.rules : []) {
    if (!isRecord(raw)) continue;
    const id = line(raw.id, 64);
    if (!id || seen.has(id) || !MODES.has(raw.mode as string)) continue;
    seen.add(id);
    rules.push({id, label: line(raw.label, 80) || id, enabled: raw.enabled !== false, mode: raw.mode as RuleMode, match: line(raw.match, 120)});
  }
  const rest = isRecord(value.rest) ? value.rest : {};
  const preset = (REST_PRESETS as readonly string[]).includes(rest.preset as string)
    ? rest.preset as RestPreset : presetOf(rest.defaultMode, rest.priorityThreshold);
  const today = isRecord(value.today) ? value.today : null;
  const released = today ? count(today.released) : null, silenced = today ? count(today.silenced) : null;
  const budget = isRecord(value.budget) ? value.budget : {};
  const long = isRecord(value.longTasks) ? value.longTasks : {};
  const wake = isRecord(value.wakeWord) ? value.wakeWord : {};
  const hourLimit = count(budget.hourLimit);
  return {
    available: value.available !== false,
    revision: count(value.revision) ?? 0,
    rules,
    rest: preset,
    today: released !== null && silenced !== null ? {released, silenced} : null,
    // The limit is shown as the broker holds it, even one the tab would not offer (set by an Agent or a policy table).
    budget: {
      hourLimit: hourLimit ?? DEFAULT_HOUR_LIMIT, writable: budget.writable === true,
      source: SOURCES.has(budget.source as string) ? budget.source as BudgetSource : budget.writable === true ? 'settings' : 'default',
    },
    longTasks: {enabled: long.enabled !== false, writable: long.writable === true, afterMs: count(long.afterMs)},
    wakeWord: {enabled: wake.enabled === true, writable: wake.writable === true},
  };
}

/**
 * How the tab draws the notch's two settings: `settable` both can be changed here; `fixed` the notch is on this phone
 * and they are shown as it uses them, but this version cannot change them; `absent` the phone has no notch.
 */
export type NotchSettings = 'settable' | 'fixed' | 'absent';

export function notchSettings(model: RulesModel): NotchSettings {
  if (model.budget.writable || model.longTasks.writable) return 'settable';
  return model.budget.source === 'default' ? 'absent' : 'fixed';
}

/** One change the tab may ask for. */
export type RulesChange =
  | {kind: 'rule'; id: string; enabled: boolean}
  | {kind: 'rest'; preset: RestPreset}
  | {kind: 'hourLimit'; value: number}
  | {kind: 'longTasks'; enabled: boolean}
  | {kind: 'wakeWord'; enabled: boolean};

/** The `fusion/rules/set` arguments for [change]: one key per call, guarded by the revision the tab last saw. */
export function changeArgs(change: RulesChange, revision: number): Json {
  const guard = revision > 0 ? {expectedRevision: revision} : {};
  switch (change.kind) {
    case 'rule': return {...guard, rule: change.id, enabled: change.enabled};
    case 'rest': return {...guard, rest: change.preset};
    case 'hourLimit': return {hourLimit: change.value};
    case 'longTasks': return {longTasks: change.enabled};
    case 'wakeWord': return {wakeWord: change.enabled};
  }
}

/** Whether the tab may offer [change] at all (a control that cannot be written is drawn disabled, not hidden). */
export function changeAllowed(model: RulesModel, change: RulesChange): boolean {
  switch (change.kind) {
    case 'rule': return model.available && model.rules.some(rule => rule.id === change.id);
    case 'rest': return model.available;
    case 'hourLimit': return model.budget.writable && Number.isInteger(change.value) && change.value >= 0 && change.value <= HOUR_LIMIT_MAX;
    case 'longTasks': return model.longTasks.writable;
    case 'wakeWord': return model.wakeWord.writable;
  }
}

/** The model as the tab shows it the moment the user makes [change], before the broker answered. */
export function applyChange(model: RulesModel, change: RulesChange): RulesModel {
  switch (change.kind) {
    case 'rule': return {...model, rules: model.rules.map(rule => rule.id === change.id ? {...rule, enabled: change.enabled} : rule)};
    case 'rest': return {...model, rest: change.preset};
    case 'hourLimit': return {...model, budget: {...model.budget, hourLimit: change.value}};
    case 'longTasks': return {...model, longTasks: {...model.longTasks, enabled: change.enabled}};
    case 'wakeWord': return {...model, wakeWord: {...model.wakeWord, enabled: change.enabled}};
  }
}

/** The copy key (src/i18n/fusion.ts) of the one line the tab shows when the broker refused a change. */
export type RulesFailure = 'setStale' | 'setUnavailable' | 'setOffline' | 'setFailed';

export function failureOf(code: unknown): RulesFailure {
  switch (code) {
    case 'AMBIENT_CONFIG_STALE': case 'FUSION_RULES_STALE': return 'setStale';
    case 'FUSION_SETTING_UNAVAILABLE': case 'FUSION_GROUP_UNAVAILABLE': case 'AMBIENT_UNAVAILABLE': case 'LIVE_FAMILY_UNAVAILABLE': return 'setUnavailable';
    case 'NATIVE_UNAVAILABLE': case 'GATEWAY_UNAVAILABLE': case 'BUSY': return 'setOffline';
    default: return 'setFailed';
  }
}

/**
 * Codes that mean the phone has no such Fusion group at all (its PR is not installed, or the app runs without the
 * broker): a tab then shows its empty state, never an error. The Saved tab uses the same test for FM-4's group.
 */
export function fusionGroupAbsent(code: unknown): boolean {
  return code === 'FUSION_GROUP_UNAVAILABLE' || code === 'LIVE_FAMILY_UNAVAILABLE' || code === 'NATIVE_UNAVAILABLE'
    || code === 'UNKNOWN_METHOD' || code === 'UNSUPPORTED_ACTION' || code === 'HAIPRO_ACTION_INVALID';
}

/**
 * The tab's state as a reducer: the model the broker last sent, the change in flight (shown at once) and the last
 * refusal. One change at a time: a control tapped while another change is out is ignored, so answers never cross.
 */
export interface RulesState {
  status: 'loading' | 'ready' | 'absent';
  /** What the broker holds. */
  held: RulesModel | null;
  /** What the tab shows: [held] with the pending change applied. */
  shown: RulesModel | null;
  pending: RulesChange | null;
  failure: RulesFailure | null;
}

export const RULES_LOADING: RulesState = Object.freeze({status: 'loading', held: null, shown: null, pending: null, failure: null});

export type RulesEvent =
  | {type: 'loaded'; model: RulesModel}
  | {type: 'absent'}
  | {type: 'change'; change: RulesChange}
  | {type: 'saved'; model: RulesModel | null}
  | {type: 'refused'; code: unknown}
  | {type: 'dismiss'};

export function reduceRules(state: RulesState, event: RulesEvent): RulesState {
  switch (event.type) {
    case 'loaded':
      // A refresh that lands while a change is out must not undo what the user just did on screen.
      return state.pending ? {...state, status: 'ready', held: event.model, shown: applyChange(event.model, state.pending)}
        : {...state, status: 'ready', held: event.model, shown: event.model};
    case 'absent':
      return state.held ? state : {...RULES_LOADING, status: 'absent'};
    case 'change':
      if (!state.held || state.pending || !changeAllowed(state.held, event.change)) return state;
      return {...state, pending: event.change, shown: applyChange(state.held, event.change), failure: null};
    case 'saved': {
      if (!state.pending || !state.held) return state;
      const held = event.model ?? applyChange(state.held, state.pending);
      return {...state, held, shown: held, pending: null, failure: null};
    }
    case 'refused':
      return state.pending ? {...state, shown: state.held, pending: null, failure: failureOf(event.code)} : state;
    case 'dismiss':
      return state.failure ? {...state, failure: null} : state;
  }
}
