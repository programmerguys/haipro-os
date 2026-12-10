// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  DEFAULT_HOUR_LIMIT, HOUR_LIMIT_CHOICES, HOUR_LIMIT_MAX, PRESET_CONFIG, REST_PRESETS, RULES_LOADING, RULES_SCHEMA, applyChange, changeAllowed, changeArgs,
  failureOf, fusionGroupAbsent, notchSettings, parseRules, presetOf, reduceRules,
} from './rules.ts';
import {fusionTextFor} from '../i18n/fusion.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');
const ACTIONS = fs.readFileSync(path.join(import.meta.dirname, 'actions.ts'), 'utf8');
const VIEW = fs.readFileSync(path.join(REPO, 'system/assistant/broker/org/agentos/lab/FusionRulesView.java'), 'utf8');

/** A `fusion/rules/get` answer as FusionRulesView.read writes it. */
const answer = (extra = {}) => ({
  schema: RULES_SCHEMA, available: true, revision: 7,
  rules: [
    {id: 'boss', label: '老板 @ 我', enabled: true, mode: 'wake_agent', match: '飞书 · 老板'},
    {id: 'family', label: '家人群 @ 我', enabled: true, mode: 'wake_agent', match: '微信 · 家人群 · "@我"'},
    {id: 'promo', label: 'promo', enabled: false, mode: 'drop', match: '短信 · "优惠"'},
  ],
  rest: {preset: 'silent', defaultMode: 'record', priorityThreshold: 'urgent'},
  today: {day: '2026-12-10', released: 2, silenced: 37, ambient: {released: 2, silenced: 37}, notch: null},
  budget: {hourLimit: 2, writable: true, source: 'settings'}, longTasks: {enabled: true, writable: true, afterMs: 20000}, wakeWord: {enabled: false, writable: false},
  ...extra,
});
const model = extra => parseRules(answer(extra));

test('the three presets round-trip: name → hub settings → name, and the table is the broker\'s', () => {
  assert.deepEqual([...REST_PRESETS], ['silent', 'context', 'wake']);
  for (const preset of REST_PRESETS) {
    const pair = PRESET_CONFIG[preset];
    assert.equal(presetOf(pair.defaultMode, pair.priorityThreshold), preset);
    assert.equal(model({rest: pair}).rest, preset, 'an answer without the name is read from the pair');
    assert.equal(model({rest: {preset, ...pair}}).rest, preset);
  }
  assert.equal(presetOf('record', 'low'), 'custom');
  assert.equal(presetOf('wake_agent', 'urgent'), 'custom');
  assert.equal(model({rest: {preset: 'loud', defaultMode: 'inject_only', priorityThreshold: 'high'}}).rest, 'context', 'an unknown name falls back to the pair');
  assert.equal(model({rest: undefined}).rest, 'custom');
  // The same table as FusionRulesView.PRESETS, so the page and the broker can never mean different settings.
  const MODES = {MODE_RECORD: 'record', MODE_INJECT: 'inject_only', MODE_WAKE: 'wake_agent'};
  const java = [...VIEW.matchAll(/m\.put\("(\w+)", new String\[\]\{AmbientEventStore\.(\w+), "(\w+)"\}\);/g)].map(([, name, mode, threshold]) => [name, MODES[mode], threshold]);
  assert.deepEqual(java, REST_PRESETS.map(preset => [preset, PRESET_CONFIG[preset].defaultMode, PRESET_CONFIG[preset].priorityThreshold]));
  // And the hub's shipped default is the middle one.
  const store = fs.readFileSync(path.join(REPO, 'system/assistant/broker/org/agentos/lab/AmbientEventStore.java'), 'utf8');
  assert.match(store, /\.put\("defaultMode", MODE_INJECT\)\.put\("priorityThreshold", "high"\)/);
});

test('an answer is read strictly where it matters and leniently where a newer broker may add', () => {
  const m = model();
  assert.deepEqual(m.rules.map(rule => [rule.id, rule.enabled, rule.mode]), [['boss', true, 'wake_agent'], ['family', true, 'wake_agent'], ['promo', false, 'drop']]);
  assert.deepEqual([m.available, m.revision, m.rest], [true, 7, 'silent']);
  assert.deepEqual(m.today, {released: 2, silenced: 37});
  assert.deepEqual([m.budget, m.longTasks, m.wakeWord], [{hourLimit: 2, writable: true, source: 'settings'}, {enabled: true, writable: true, afterMs: 20000}, {enabled: false, writable: false}]);
  for (const junk of [null, undefined, 'x', [], {}, {schema: 'haipro.fusion-rules/2'}, {...answer(), schema: undefined}]) assert.equal(parseRules(junk), null);
  // Rows it cannot trust are dropped, never shown: no id, an unknown mode, a second row with the same id.
  const odd = model({rules: [{id: 'a', mode: 'wake_agent'}, {mode: 'record'}, {id: 'b', mode: 'shout'}, {id: 'a', mode: 'record'}, 'junk', null]});
  assert.deepEqual(odd.rules, [{id: 'a', label: 'a', enabled: true, mode: 'wake_agent', match: ''}]);
  // Unknown keys are ignored; missing parts read as "cannot be changed here".
  const bare = parseRules({schema: RULES_SCHEMA, future: {anything: 1}});
  assert.deepEqual([bare.available, bare.rules, bare.rest, bare.today, bare.revision], [true, [], 'custom', null, 0]);
  assert.deepEqual([bare.budget, bare.longTasks, bare.wakeWord], [{hourLimit: DEFAULT_HOUR_LIMIT, writable: false, source: 'default'}, {enabled: true, writable: false, afterMs: null}, {enabled: false, writable: false}]);
  assert.equal(model({available: false}).available, false);
  assert.equal(model({today: {released: 2}}).today, null, 'half a count is no count');
  assert.equal(model({budget: {hourLimit: 20, writable: true}}).budget.hourLimit, 20, 'a limit set elsewhere is shown as it is');
  assert.equal(model({budget: {hourLimit: -1}}).budget.hourLimit, DEFAULT_HOUR_LIMIT);
});

test('a change is one key for fusion/rules/set, guarded by the revision where the hub checks one', () => {
  for (const operation of ['rules/get', 'rules/set', 'rules/recent', 'apps/list']) assert.ok(ACTIONS.includes(`'${operation}'`), operation);
  assert.deepEqual(changeArgs({kind: 'rule', id: 'boss', enabled: false}, 7), {expectedRevision: 7, rule: 'boss', enabled: false});
  assert.deepEqual(changeArgs({kind: 'rest', preset: 'wake'}, 7), {expectedRevision: 7, rest: 'wake'});
  assert.deepEqual(changeArgs({kind: 'rest', preset: 'wake'}, 0), {rest: 'wake'}, 'no revision read yet: no guard');
  assert.deepEqual(changeArgs({kind: 'hourLimit', value: 1}, 7), {hourLimit: 1});
  assert.deepEqual(changeArgs({kind: 'longTasks', enabled: false}, 7), {longTasks: false});
  assert.deepEqual(changeArgs({kind: 'wakeWord', enabled: true}, 7), {wakeWord: true});
  // The keys the broker's write() accepts.
  for (const key of ['rule', 'rest', 'hourLimit', 'longTasks', 'wakeWord']) assert.ok(VIEW.includes(`"${key}"`), key);
  assert.match(VIEW, /MAX_HOUR_LIMIT = 12/);
  assert.equal(HOUR_LIMIT_MAX, 12);
  assert.deepEqual([...HOUR_LIMIT_CHOICES], [1, 2, 3, 5, 0]);
  assert.ok(HOUR_LIMIT_CHOICES.every(limit => limit >= 0 && limit <= HOUR_LIMIT_MAX));
});

test('the notch\'s settings are changeable, shown as the notch uses them, or not there', () => {
  // The three sources the broker names (FusionRulesView.read), and nothing else.
  for (const source of ['settings', 'notch', 'default']) assert.ok(VIEW.includes(`"${source}"`), source);
  assert.equal(notchSettings(model()), 'settable');
  // The notch as merged: it reports its limit in the feed and keeps no user settings.
  const fixed = model({budget: {hourLimit: 3, writable: false, source: 'notch'}, longTasks: {enabled: true, writable: false, afterMs: 20000}});
  assert.deepEqual([notchSettings(fixed), fixed.budget.hourLimit, fixed.budget.source], ['fixed', 3, 'notch']);
  assert.ok(!changeAllowed(fixed, {kind: 'hourLimit', value: 1}) && !changeAllowed(fixed, {kind: 'longTasks', enabled: false}));
  // A phone without the notch: the shipped default.
  const absent = model({budget: {hourLimit: 2, writable: false, source: 'default'}, longTasks: {enabled: true, writable: false}});
  assert.equal(notchSettings(absent), 'absent');
  // An answer without a source (an older broker): writable means settings, anything else the default.
  assert.equal(model({budget: {hourLimit: 2, writable: true}}).budget.source, 'settings');
  assert.equal(model({budget: {hourLimit: 2, writable: false}}).budget.source, 'default');
  assert.equal(model({budget: {hourLimit: 2, writable: false, source: 'moon'}}).budget.source, 'default');
  assert.equal(notchSettings(model({budget: {hourLimit: 2, writable: false}, longTasks: {enabled: true, writable: true}})), 'settable');
  // The copy for each state exists in both languages and says a different thing.
  for (const language of ['zh', 'en']) {
    const text = fusionTextFor(language);
    assert.equal(new Set([text.budgetSub, text.budgetFixed, text.notchAbsent]).size, 3, language);
    assert.ok(text.longTasksFixed.includes('{seconds}') && !text.longTasksFixedPlain.includes('{'), language);
  }
});

test('a control that cannot be written is never offered', () => {
  const full = model();
  assert.ok(changeAllowed(full, {kind: 'rule', id: 'boss', enabled: false}));
  assert.ok(!changeAllowed(full, {kind: 'rule', id: 'nobody', enabled: false}));
  assert.ok(changeAllowed(full, {kind: 'hourLimit', value: 0}) && changeAllowed(full, {kind: 'longTasks', enabled: false}));
  assert.ok(!changeAllowed(full, {kind: 'hourLimit', value: 13}) && !changeAllowed(full, {kind: 'hourLimit', value: 1.5}) && !changeAllowed(full, {kind: 'hourLimit', value: -1}));
  assert.ok(!changeAllowed(full, {kind: 'wakeWord', enabled: true}), 'this build has no wake word');
  const today = model({budget: {hourLimit: 2, writable: false}, longTasks: {enabled: true, writable: false}});
  assert.ok(!changeAllowed(today, {kind: 'hourLimit', value: 1}) && !changeAllowed(today, {kind: 'longTasks', enabled: false}));
  const noHub = model({available: false, rules: []});
  assert.ok(!changeAllowed(noHub, {kind: 'rest', preset: 'silent'}) && !changeAllowed(noHub, {kind: 'rule', id: 'boss', enabled: true}));
});

test('a change shows at once, and the broker\'s answer replaces the whole model', () => {
  let state = reduceRules(RULES_LOADING, {type: 'loaded', model: model()});
  assert.deepEqual([state.status, state.pending, state.failure], ['ready', null, null]);
  state = reduceRules(state, {type: 'change', change: {kind: 'rule', id: 'family', enabled: false}});
  assert.equal(state.shown.rules[1].enabled, false, 'shown at once');
  assert.equal(state.held.rules[1].enabled, true, 'what the broker holds is unchanged until it answers');
  const saved = model({revision: 8, rules: answer().rules.map(rule => rule.id === 'family' ? {...rule, enabled: false} : rule), today: {released: 3, silenced: 37}});
  state = reduceRules(state, {type: 'saved', model: saved});
  assert.deepEqual([state.pending, state.held.revision, state.shown.today, state.shown.rules[1].enabled], [null, 8, {released: 3, silenced: 37}, false]);
  // An answer that is not a model (an older broker): keep what was shown.
  state = reduceRules(state, {type: 'change', change: {kind: 'hourLimit', value: 5}});
  state = reduceRules(state, {type: 'saved', model: null});
  assert.deepEqual([state.held.budget.hourLimit, state.pending], [5, null]);
});

test('a refused change puts the control back and says why in one line', () => {
  const zh = fusionTextFor('zh'), en = fusionTextFor('en');
  let state = reduceRules(RULES_LOADING, {type: 'loaded', model: model()});
  state = reduceRules(state, {type: 'change', change: {kind: 'rest', preset: 'wake'}});
  assert.equal(state.shown.rest, 'wake');
  state = reduceRules(state, {type: 'refused', code: 'AMBIENT_CONFIG_STALE'});
  assert.deepEqual([state.shown.rest, state.pending, state.failure], ['silent', null, 'setStale']);
  assert.equal(state.shown, state.held, 'back to exactly what the broker holds');
  assert.deepEqual(['AMBIENT_CONFIG_STALE', 'FUSION_SETTING_UNAVAILABLE', 'FUSION_GROUP_UNAVAILABLE', 'GATEWAY_UNAVAILABLE', 'BUSY', 'FUSION_ARGUMENT_INVALID', undefined].map(failureOf),
    ['setStale', 'setUnavailable', 'setUnavailable', 'setOffline', 'setOffline', 'setFailed', 'setFailed']);
  for (const key of ['setStale', 'setUnavailable', 'setOffline', 'setFailed']) assert.ok(zh[key] && en[key] && zh[key] !== en[key], key);
  assert.equal(reduceRules(state, {type: 'dismiss'}).failure, null);
  // The next change clears the line by itself.
  assert.equal(reduceRules(state, {type: 'change', change: {kind: 'longTasks', enabled: false}}).failure, null);
  assert.equal(reduceRules(reduceRules(RULES_LOADING, {type: 'loaded', model: model()}), {type: 'refused', code: 'X'}).failure, null, 'nothing pending: nothing refused');
});

test('one change at a time: answers never cross, and a refresh never undoes what the user just did', () => {
  let state = reduceRules(RULES_LOADING, {type: 'loaded', model: model()});
  const first = reduceRules(state, {type: 'change', change: {kind: 'rule', id: 'boss', enabled: false}});
  const second = reduceRules(first, {type: 'change', change: {kind: 'rest', preset: 'wake'}});
  assert.equal(second, first, 'a second change while one is out is ignored');
  // A refresh lands while the change is out: the screen keeps showing the change over the fresh model.
  const refreshed = reduceRules(first, {type: 'loaded', model: model({revision: 9, today: {released: 5, silenced: 40}})});
  assert.deepEqual([refreshed.shown.rules[0].enabled, refreshed.shown.today, refreshed.held.rules[0].enabled, refreshed.held.revision], [false, {released: 5, silenced: 40}, true, 9]);
  // A change the model does not allow is not even shown.
  state = reduceRules(RULES_LOADING, {type: 'loaded', model: model({wakeWord: {enabled: false, writable: false}})});
  assert.equal(reduceRules(state, {type: 'change', change: {kind: 'wakeWord', enabled: true}}), state);
  assert.equal(reduceRules(RULES_LOADING, {type: 'change', change: {kind: 'rest', preset: 'wake'}}), RULES_LOADING, 'nothing loaded: nothing to change');
  assert.equal(reduceRules(RULES_LOADING, {type: 'saved', model: model()}), RULES_LOADING);
});

test('no settings group on this phone is an empty tab, not an error', () => {
  for (const code of ['FUSION_GROUP_UNAVAILABLE', 'LIVE_FAMILY_UNAVAILABLE', 'NATIVE_UNAVAILABLE', 'UNKNOWN_METHOD', 'UNSUPPORTED_ACTION', 'HAIPRO_ACTION_INVALID']) assert.ok(fusionGroupAbsent(code), code);
  for (const code of ['GATEWAY_UNAVAILABLE', 'BUSY', 'AMBIENT_CONFIG_STALE', undefined, null]) assert.ok(!fusionGroupAbsent(code), String(code));
  const absent = reduceRules(RULES_LOADING, {type: 'absent'});
  assert.deepEqual([absent.status, absent.shown], ['absent', null]);
  // Once something was read, a later failed refresh keeps it on screen.
  const ready = reduceRules(RULES_LOADING, {type: 'loaded', model: model()});
  assert.equal(reduceRules(ready, {type: 'absent'}), ready);
});

test('applyChange touches only what was changed', () => {
  const base = model();
  const after = applyChange(base, {kind: 'rule', id: 'promo', enabled: true});
  assert.deepEqual(after.rules.map(rule => rule.enabled), [true, true, true]);
  assert.deepEqual({...after, rules: base.rules}, base);
  assert.equal(applyChange(base, {kind: 'hourLimit', value: 0}).budget.hourLimit, 0);
  assert.equal(applyChange(base, {kind: 'longTasks', enabled: false}).longTasks.enabled, false);
  assert.equal(applyChange(base, {kind: 'longTasks', enabled: false}).longTasks.afterMs, 20000);
  assert.equal(applyChange(base, {kind: 'wakeWord', enabled: true}).wakeWord.enabled, true);
});
