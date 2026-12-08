import test from 'node:test';
import assert from 'node:assert/strict';
import {compareProjects, localProject, parseLocalProjects, parseProject, parseProjectList, projectToUpdateDraft, projectUpdatePayload, sortProjects} from './projects.ts';
import {ProjectsStore} from '../hooks/projectsClient.ts';
import {botActivityAt, botRowPresentation} from '../chat/botRowState.ts';

const NOW = 1_765_000_000_000;
const row = (id, fields = {}) => ({id, name: `Bot ${id}`, icon: 'code', conversationId: `conv-${id}`, archived: false, runningTaskCount: 0,
  createdAtMs: NOW - 100_000, updatedAtMs: NOW - 50_000, ...fields});
const memory = () => {
  let saved = null;
  return {read: async () => saved, write: async json => { saved = json; }, get saved() { return saved; }};
};
const deferred = () => {
  let resolve, reject;
  const promise = new Promise((ok, fail) => { resolve = ok; reject = fail; });
  return {promise, resolve, reject};
};

test('protocol: pinned, pinnedAtMs and lastActivityAtMs parse; an older system falls back to lastMessageAt / updatedAtMs / createdAtMs', () => {
  const fresh = parseProject(row('a', {pinned: true, pinnedAtMs: NOW - 5, lastActivityAtMs: NOW - 1}));
  assert.deepEqual([fresh.pinned, fresh.pinnedAtMs, fresh.lastActivityAtMs], [true, NOW - 5, NOW - 1]);
  const old = parseProject(row('b'));
  assert.deepEqual([old.pinned, old.pinnedAtMs, old.lastActivityAtMs], [false, 0, NOW - 50_000], 'no fields: unpinned, active at its last edit');
  assert.equal(parseProject(row('c', {lastMessageAt: NOW - 10})).lastActivityAtMs, NOW - 10, 'an older system\'s lastMessageAt counts');
  assert.equal(parseProject(row('d', {updatedAtMs: 0, createdAtMs: NOW - 7})).lastActivityAtMs, NOW - 7, 'then its creation');
  assert.equal(parseProject(row('e', {lastActivityAtMs: NOW - 900_000})).lastActivityAtMs, NOW - 50_000, 'never older than its own edit');
  assert.deepEqual([parseProject(row('f', {pinned: 'yes', pinnedAtMs: NOW})).pinned, parseProject(row('f', {pinned: false, pinnedAtMs: NOW})).pinnedAtMs],
    [false, 0], 'only true pins; an unpinned Bot has no pin time');
  assert.equal(parseProject(row('g', {lastActivityAtMs: 'soon', pinned: true, pinnedAtMs: -3})).pinnedAtMs, 0, 'junk is dropped');
});

test('order: pinned group first, each group by last activity; ties by pin time, edit, creation, then id; no sort control needed', () => {
  const list = parseProjectList({projects: [
    row('quiet', {lastActivityAtMs: NOW - 9_000}),
    row('busy', {lastActivityAtMs: NOW - 3_000}),
    row('pinOld', {pinned: true, pinnedAtMs: NOW - 500, lastActivityAtMs: NOW - 20_000}),
    row('pinNew', {pinned: true, pinnedAtMs: NOW - 100, lastActivityAtMs: NOW - 30_000}),
    row('gone', {archived: true, pinned: true, lastActivityAtMs: NOW}),
  ]});
  assert.deepEqual(list.map(p => p.id), ['pinOld', 'pinNew', 'busy', 'quiet'], 'pinned on top even when less active; archived left out');
  const tie = (id, fields) => ({id, pinned: true, pinnedAtMs: 0, lastActivityAtMs: 5, updatedAtMs: 0, createdAtMs: 0, ...fields});
  assert.deepEqual(sortProjects([tie('e', {}), tie('d', {createdAtMs: 1}), tie('c', {updatedAtMs: 1}), tie('b', {pinnedAtMs: 1}), tie('a', {})]).map(p => p.id),
    ['b', 'c', 'd', 'a', 'e']);
  assert.equal(compareProjects(tie('x', {}), tie('x', {})), 0, 'stable: equal rows compare equal');
  // The sidebar folds in the phone's live view of a conversation.
  const thread = {id: 'conv-quiet', title: '', preview: '', updatedAt: Math.floor((NOW - 10) / 1000)};
  assert.equal(botActivityAt(list[3], thread), Math.floor((NOW - 10) / 1000) * 1000, 'a conversation clock in seconds is read as ms');
  const live = sortProjects(list, p => botActivityAt(p, p.id === 'quiet' ? thread : undefined)).map(p => p.id);
  assert.deepEqual(live, ['pinOld', 'pinNew', 'quiet', 'busy'], 'live activity reorders within the group, never past the pins');
});

test('row time: the Bot\'s real last activity, not its last edit', () => {
  const project = parseProject(row('a', {lastActivityAtMs: NOW - 2_000, updatedAtMs: NOW - 900_000, lastMessagePreview: 'done'}));
  assert.equal(botRowPresentation({project, language: 'en'}).timestampMs, NOW - 2_000);
  const viaThread = botRowPresentation({project, language: 'en', thread: {id: 'conv-a', title: '', preview: 'x', updatedAt: NOW - 500, activityAt: NOW - 400}});
  assert.equal(viaThread.timestampMs, NOW - 400);
});

test('settings payload never carries pinned: an edit from an older or newer client leaves the pin alone', () => {
  const project = parseProject(row('a', {pinned: true, pinnedAtMs: NOW}));
  assert.equal('pinned' in projectUpdatePayload(project.id, projectToUpdateDraft(project)), false);
});

test('setPinned: the list moves at once, sends only {id, pinned}, and takes the system\'s answer', async () => {
  const calls = [];
  const answers = [];
  const call = async (op, fields) => {
    calls.push([op, fields]);
    if (op === 'list') return {projects: [row('a', {lastActivityAtMs: NOW - 1}), row('b', {lastActivityAtMs: NOW - 2})]};
    const answer = deferred();
    answers.push(answer);
    return answer.promise;
  };
  const store = new ProjectsStore(call, memory(), () => NOW);
  await store.refresh();
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['a', 'b']);
  const pending = store.setPinned('b', true);
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['b', 'a'], 'pinned on top before the system answers');
  assert.deepEqual([store.snapshot().projects[0].pinned, store.snapshot().projects[0].pinnedAtMs], [true, NOW]);
  assert.deepEqual(calls.at(-1), ['update', {id: 'b', pinned: true}]);
  answers[0].resolve({project: row('b', {pinned: true, pinnedAtMs: NOW - 7, lastActivityAtMs: NOW - 2})});
  const answered = await pending;
  assert.equal(answered.pinnedAtMs, NOW - 7);
  assert.equal(store.snapshot().projects[0].pinnedAtMs, NOW - 7, 'the system\'s pin time replaces the guess');
});

test('setPinned: a refusal (e.g. an older system: UNSUPPORTED_PARAMETER) puts the pin back; a late answer of an older toggle is ignored', async () => {
  const answers = [];
  const call = async op => {
    if (op === 'list') return {projects: [row('a', {lastActivityAtMs: NOW - 1}), row('b', {lastActivityAtMs: NOW - 2})]};
    const answer = deferred();
    answers.push(answer);
    return answer.promise;
  };
  const store = new ProjectsStore(call, memory(), () => NOW);
  await store.refresh();
  const refused = store.setPinned('b', true);
  answers[0].reject(Object.assign(new Error('UNSUPPORTED_PARAMETER'), {code: 'UNSUPPORTED_PARAMETER'}));
  await assert.rejects(refused, /UNSUPPORTED_PARAMETER/);
  assert.deepEqual(store.snapshot().projects.map(p => [p.id, p.pinned, p.pinnedAtMs]), [['a', false, 0], ['b', false, 0]], 'rolled back, order restored');

  // Pin, then unpin quickly: the first answer arrives last and must not undo the unpin.
  const first = store.setPinned('a', true);
  const second = store.setPinned('a', false);
  answers[2].resolve({project: row('a', {pinned: false, pinnedAtMs: 0, lastActivityAtMs: NOW - 1})});
  await second;
  answers[1].resolve({project: row('a', {pinned: true, pinnedAtMs: NOW, lastActivityAtMs: NOW - 1})});
  await first;
  assert.equal(store.snapshot().projects.find(p => p.id === 'a').pinned, false, 'the newest toggle wins');
  const failingOld = store.setPinned('a', true);
  const newest = store.setPinned('a', false);
  answers[4].resolve({project: row('a', {pinned: false, lastActivityAtMs: NOW - 1})});
  await newest;
  answers[3].reject(new Error('timeout'));
  await assert.rejects(failingOld);
  assert.equal(store.snapshot().projects.find(p => p.id === 'a').pinned, false, 'an older request failing late does not roll the newest back');
  await assert.rejects(store.setPinned('missing', true), /PROJECT_NOT_FOUND/);
});

test('a list read that started before a pin never overwrites it: the store reads again', async () => {
  let reads = 0;
  const firstRead = deferred();
  const call = async (op, fields) => {
    if (op === 'list') {
      reads++;
      if (reads === 1) return {projects: [row('a'), row('b')]};
      if (reads === 2) return firstRead.promise;
      return {projects: [row('a'), row('b', {pinned: true, pinnedAtMs: NOW})]};
    }
    return {project: row(fields.id, {pinned: fields.pinned, pinnedAtMs: NOW})};
  };
  const store = new ProjectsStore(call, memory(), () => NOW);
  await store.refresh();
  const refreshing = store.refresh();
  await store.setPinned('b', true);
  firstRead.resolve({projects: [row('a'), row('b')]});
  await refreshing;
  assert.equal(reads, 3, 'the stale answer was dropped and the list read again');
  assert.equal(store.snapshot().projects[0].id, 'b');
  assert.equal(store.snapshot().projects[0].pinned, true);
});

test('archive: the Bot leaves the list at once; a refusal puts it back in order', async () => {
  const sent = [];
  let refuse = false;
  const call = async (op, fields) => {
    if (op === 'list') return {projects: [row('a', {lastActivityAtMs: NOW - 1}), row('b', {lastActivityAtMs: NOW - 2})]};
    sent.push(fields);
    if (refuse) throw Object.assign(new Error('PROJECT_UNAVAILABLE'), {code: 'PROJECT_UNAVAILABLE'});
    return {project: row(fields.id, {archived: true})};
  };
  const store = new ProjectsStore(call, memory(), () => NOW);
  await store.refresh();
  await store.archive('a');
  assert.deepEqual(sent, [{id: 'a', archived: true}], 'only {id, archived}');
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['b']);
  await store.refresh();
  refuse = true;
  await assert.rejects(store.archive('a'), /PROJECT_UNAVAILABLE/);
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['a', 'b'], 'back where it was');
  await store.archive('nope');
});

test('older system (no projects action): pins and archives stay on this phone and survive a restart', async () => {
  const storage = memory();
  const unsupported = async () => { throw Object.assign(new Error('UNSUPPORTED_ACTION'), {code: 'UNSUPPORTED_ACTION'}); };
  let clock = NOW;
  let n = 0;
  const store = new ProjectsStore(unsupported, storage, () => clock, () => `local-${++n}`);
  await store.refresh();
  await store.create({name: 'First'});
  clock += 1000;
  await store.create({name: 'Second'});
  assert.deepEqual(store.snapshot().projects.map(p => p.name), ['Second', 'First']);
  await store.setPinned('local-1', true);
  assert.deepEqual(store.snapshot().projects.map(p => [p.name, p.pinned]), [['First', true], ['Second', false]]);
  const reopened = parseLocalProjects(storage.saved);
  assert.equal(reopened.find(p => p.id === 'local-1').pinned, true, 'the pin is saved with the phone\'s Bots');
  await store.archive('local-2');
  assert.deepEqual(parseLocalProjects(storage.saved).map(p => p.id), ['local-1']);
  assert.deepEqual([localProject({name: 'x'}, NOW, 'l').pinned, localProject({name: 'x'}, NOW, 'l').lastActivityAtMs], [false, NOW]);
});
