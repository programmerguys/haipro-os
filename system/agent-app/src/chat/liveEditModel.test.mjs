import assert from 'node:assert/strict';
import test from 'node:test';
import {readFileSync} from 'node:fs';
import {bindPair, changeSelection, displaySettings, editDefinition, initialOptions, initialSelection, prepareEdit, previewField, reconcileEditor, scopedRuns, writeEdit} from './liveEditModel.ts';

const a = {source: 'phone', threadId: 'a', brokerTaskId: '11', objectRef: 'oa', runRef: 'ra'};
const b = {source: 'phone', threadId: 'b', brokerTaskId: '12', objectRef: 'ob', runRef: 'rb'};
const thread = {origin: 'phone', id: 'not-a-broker-id', threadId: 'a'};

test('only runs in scope are selectable, never preselect an ambiguous or missing run', () => {
  const rows = [a, b, a, {...a, source: 'delegate', objectRef: 'm'}];
  assert.deepEqual(scopedRuns(rows, [thread]), [a]);
  assert.deepEqual(scopedRuns(rows, [thread], 'b'), [a, b]);
  assert.deepEqual(scopedRuns(rows, [], 'a'), [a]);
  assert.deepEqual(initialSelection([a, b], thread), ['oa']);
  assert.deepEqual(initialSelection([a, {...a, objectRef: 'oc'}], thread), []);
  assert.deepEqual(initialSelection([{...a, runRef: null}], thread), []);
  assert.deepEqual(changeSelection(['oa'], b), ['oa', 'ob']);
  assert.deepEqual(changeSelection(['oa', 'ob'], a), ['ob']);
  assert.deepEqual(changeSelection(['oa', 'ob'], {...a, objectRef: 'c'}), ['oa', 'ob']);
  assert.deepEqual(bindPair([a, b], ['oa', 'ob']), [{objectRef: 'oa', runRef: 'ra'}, {objectRef: 'ob', runRef: 'rb'}]);
  assert.throws(() => bindPair([a], ['oa', 'ob']), /STALE_TARGET/);
  assert.throws(() => bindPair([a, {...b, carrierTaskId: '11'}], ['oa', 'ob']), /SAME_RUN/);
  assert.throws(() => bindPair([a, {...b, runRef: 'ra'}], ['oa', 'ob']), /SAME_RUN/);
});

test('composed view and rule round-trip with the real broker comparison fixture', () => {
  const fixture = JSON.parse(readFileSync(new URL('../../../../spec/live-capability/fixtures/compare.json', import.meta.url)));
  const options = {...initialOptions, kind: 'compare', defer: true};
  assert.deepEqual(editDefinition(options), fixture);
  assert.deepEqual(displaySettings({active: {'task.compare': {definition: fixture}}}, 'compare'), options);
  const all = editDefinition({...options, defer: false, show: 'all'});
  assert.equal(all.notify.memberDone, 'inherit');
  assert.equal(all.notify.needs, 'inherit');
  assert.equal(all.notify.failed, 'inherit');
  assert.equal(all.steps.at(-1).show, 'all');
  for (const display of ['elapsed', 'progress', 'compact']) {
    const detail = editDefinition({...initialOptions, display});
    assert.equal(detail.steps[0].show, display);
    assert.equal(detail.targets.arity, 1);
    assert.equal(detail.notify, undefined);
  }
});

test('pending and stale previews never mutate, lost commit answers query the same receipt once', async () => {
  const operations = [];
  const plan = {planId: 'p1', planDigest: 'hash', expectedRootRev: 'r1', definition: editDefinition(initialOptions),
    scope: 'type', route: 'genui', requiresReload: false, effectCount: 0};
  const preview = await prepareEdit(async op => { operations.push(op); return plan; }, initialOptions, 'r1', 's1');
  assert.equal(preview, plan);
  assert.deepEqual(operations, ['plan', 'preview']);
  for (const patch of [{expectedRootRev: 'r2'}, {planDigest: 'bad'}, {effectCount: 1}, {requiresReload: true}]) {
    await assert.rejects(prepareEdit(async op => op === 'plan' ? plan : {...plan, ...patch}, initialOptions, 'r1', 's1'), /PLAN_STALE/);
  }
  const hits = [];
  const result = await writeEdit(async (op, args) => {
    hits.push([op, args.requestId]);
    if (op === 'apply') throw new Error('timeout');
    return {requestId: 's2', rootRev: 'r3', activation: 'committed'};
  }, 'apply', {}, 's2');
  assert.deepEqual(hits, [['apply', 's2'], ['receipt', 's2']]);
  assert.equal(result.rootRev, 'r3');
  for (const activation of ['pending', 'rejected', 'rolled_back']) {
    await assert.rejects(writeEdit(async () => ({requestId: 's3', rootRev: 'r3', activation}), 'apply', {}, 's3'), /NOT_CONFIRMED/);
  }
});

test('a preview uses actual progress and elapsed time and preserves unavailable data', () => {
  const running = {...a, state: 'running', startedAt: 1000, progress: {done: 2, total: 7}};
  assert.equal(previewField(running, 'progress', 10000), '2 / 7');
  assert.equal(previewField(running, 'elapsed', 71000), '01:10');
  assert.equal(previewField({...running, state: 'done', updatedAt: 9000}, 'elapsed', 71000), '00:08');
  assert.equal(previewField({...running, progress: {done: 3, total: 1}}, 'progress', 10000), null);
  assert.equal(previewField(a, 'elapsed', 10000), null);
});

test('a remote undo follows saved choices, protects drafts on both tabs and ignores unrelated writes', () => {
  const state = (rootRev, display, defer) => ({rootRev, active: {
    'task.detail': {revId: display, enabled: true, definition: editDefinition({...initialOptions, display})},
    'task.compare': {revId: String(defer), enabled: true, definition: editDefinition({...initialOptions, kind: 'compare', defer})},
  }});
  const compact = state('r24', 'compact', false);
  const reverted = state('r25', 'progress', false);
  const clean = displaySettings(compact, 'detail');
  assert.deepEqual(reconcileEditor(compact, reverted, clean),
    {updated: displaySettings(reverted, 'detail'), conflict: false});
  const draft = {...clean, display: 'elapsed'};
  assert.deepEqual(reconcileEditor(compact, reverted, draft), {updated: draft, conflict: true});
  assert.deepEqual(reconcileEditor(compact, {...compact, rootRev: 'other'}, draft), {updated: draft, conflict: false});
  const pair = {...clean, show: 'all'};
  assert.deepEqual(reconcileEditor(compact, state('r26', 'progress', true), pair),
    {updated: {...pair, display: 'progress'}, conflict: true});
  assert.deepEqual(reconcileEditor(compact, reverted, {...clean, display: 'progress'}),
    {updated: displaySettings(reverted, 'detail'), conflict: false});
});
