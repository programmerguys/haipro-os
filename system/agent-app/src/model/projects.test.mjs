import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isValidAbsolutePath, localProject, parseBotPulse, parseBotTriggers, parseKeywordsInput, parseLocalProjects,
  parseProject, parseProjectAnswer, parseProjectList, parseProjectPaths, parseProjectTasks, projectFields,
  projectsUnsupported, projectToUpdateDraft, projectUpdateDirty, projectUpdatePayload, RECENT_MS, shortDuration,
  stripDuration, stripTasks, validateProjectUpdate,
} from './projects.ts';
import {parseDelegation} from './delegation.ts';
import {computerRoster} from './computers.ts';
import {ProjectsStore} from '../hooks/projectsClient.ts';

const NOW = 1_765_000_000_000;
const row = (id, fields = {}) => ({id, name: `Project ${id}`, icon: 'code', conversationId: `conv-${id}`, archived: false, runningTaskCount: 0,
  createdAtMs: NOW - 100_000, updatedAtMs: NOW - 50_000, ...fields});

test('projects list: the contract’s fields parse; archived, nameless and duplicate rows are left out; newest first', () => {
  const list = parseProjectList({ok: true, projects: [
    row('a', {updatedAtMs: NOW - 9_000, defaultNodeId: 'mac-mini', defaultCwd: '~/work/shop', defaultProvider: 'claude', defaultModel: 'claude-opus-5-5',
      systemPrompt: 'Ship small PRs.', runningTaskCount: 2, latestSummary: 'Checkout tests green'}),
    row('b', {updatedAtMs: NOW - 1_000, icon: 'not-an-icon'}),
    row('a'), row('c', {archived: true}), {id: 'd'}, null, 'junk',
  ]});
  assert.deepEqual(list.map(project => project.id), ['b', 'a']);
  assert.equal(list[0].icon, 'folder', 'an unknown glyph falls back to the folder');
  assert.deepEqual(list[1], {id: 'a', name: 'Project a', icon: 'code', conversationId: 'conv-a', defaultNodeId: 'mac-mini', defaultCwd: '~/work/shop',
    paths: ['~/work/shop'],
    defaultProvider: 'claude', defaultModel: 'claude-opus-5-5', systemPrompt: 'Ship small PRs.', archived: false, runningTaskCount: 2,
    latestSummary: 'Checkout tests green', pinned: false, pinnedAtMs: 0, lastActivityAtMs: NOW - 9_000, createdAtMs: NOW - 100_000, updatedAtMs: NOW - 9_000});
  assert.deepEqual(parseProjectList({}), []);
  assert.equal(parseProjectAnswer({ok: true, project: row('z')}).id, 'z');
  assert.equal(parseProjectAnswer({ok: true}), null);
  assert.equal(parseProject({...row('x'), local: true}).local, true);
});

test('project tasks: kinds and statuses parse defensively; the prompt is kept whole', () => {
  const tasks = parseProjectTasks({ok: true, tasks: [
    {id: 'dg_0123456789abcdef', kind: 'remote_delegate', title: 'Fix flaky test', prompt: 'Fix the flaky checkout test\nand open a PR', status: 'running',
      nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude', model: 'claude-opus-5-5', projectId: 'proj_0123456789abcdef', startedAtMs: NOW - 60_000, updatedAtMs: NOW},
    {id: 'dg_fedcba9876543210', kind: 'imported', title: 'Adopted session', prompt: 'Continue PR', status: 'completed',
      nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'codex', startedAtMs: NOW - 50_000, updatedAtMs: NOW - 5_000},
    {id: 't-1', kind: 'local_task', prompt: 'Plan the trip', status: 'inProgress', startedAtMs: NOW - 10_000},
    {id: 't-1'}, {kind: 'local'},
  ]});
  assert.equal(tasks.length, 3);
  assert.equal(tasks[0].kind, 'delegate');
  assert.equal(tasks[0].prompt, 'Fix the flaky checkout test\nand open a PR');
  assert.deepEqual([tasks[1].kind, tasks[1].status], ['imported', 'completed']);
  assert.deepEqual([tasks[2].kind, tasks[2].status, tasks[2].title], ['local', 'running', 'Plan the trip']);
  const strip = stripTasks({project: tasks, restrict: true}, NOW);
  assert.equal(strip.find(t => t.id === 'dg_0123456789abcdef')?.taskId, 'dg_0123456789abcdef');
  assert.equal(strip.find(t => t.id === 'dg_fedcba9876543210')?.taskId, 'dg_fedcba9876543210');
});

test('create sends only the contract’s fields, trimmed; unsupported codes are recognised', () => {
  assert.deepEqual(projectFields({name: '  Shop  ', icon: 'rocket', defaultNodeId: 'mac-mini', defaultCwd: ' ~/work/shop ', systemPrompt: ''}),
    {name: 'Shop', icon: 'rocket', defaultNodeId: 'mac-mini', defaultCwd: '~/work/shop', paths: ['~/work/shop']});
  assert.deepEqual(projectFields({name: 'Fullstack', paths: [' /Users/haipro/web ', '/Users/haipro/api', '/Users/haipro/web']}),
    {name: 'Fullstack', defaultCwd: '/Users/haipro/web', paths: ['/Users/haipro/web', '/Users/haipro/api']});
  for (const code of ['UNSUPPORTED_ACTION', 'UNSUPPORTED_PROJECT_OPERATION', 'NATIVE_UNAVAILABLE']) assert.equal(projectsUnsupported(code), true);
  assert.equal(projectsUnsupported('BUSY'), false);
  const del = parseDelegation({taskId: 'dg_00000001abcdef', status: 'running', projectId: 'proj_0123456789abcdef', startedAtMs: NOW});
  assert.equal(del?.projectId, 'proj_0123456789abcdef');
});

test('the strip: open work first, then recent; nothing open or recent means no strip at all', () => {
  const runs = [
    parseDelegation({taskId: 'dg_00000001abcdef', title: 'Redesign settings', nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude', model: 'claude-opus-5-5',
      status: 'running', startedAtMs: NOW - 155_000}),
    parseDelegation({taskId: 'dg_00000002abcdef', title: 'Audit deps', nodeId: 'macbook-air', nodeLabel: 'MacBook Air', provider: 'codex', model: 'gpt-6.2-sol',
      status: 'completed', startedAtMs: NOW - 900_000, finishedAtMs: NOW - 600_000}),
    parseDelegation({taskId: 'dg_00000003abcdef', title: 'Old run', nodeId: 'mac-mini', status: 'completed', startedAtMs: NOW - RECENT_MS - 900_000,
      finishedAtMs: NOW - RECENT_MS - 60_000}),
  ];
  const roster = computerRoster(runs);
  // A background run dispatched on this phone (a project task with no computer) and the main conversation's own turn.
  const project = [{id: 'p1', kind: 'delegate', title: 'Plan weekend', prompt: '', status: 'needsYou', startedAtMs: NOW - 30_000, updatedAtMs: NOW - 30_000},
    {id: 'turn-1', kind: 'local', title: 'How is it going?', prompt: '', status: 'running', startedAtMs: NOW - 1_000, updatedAtMs: NOW}];
  const strip = stripTasks({project, delegations: runs, roster}, NOW);
  assert.deepEqual(strip.map(task => [task.id, task.status]), [['p1', 'needsYou'], ['dg_00000001abcdef', 'running'], ['dg_00000002abcdef', 'done']]);
  assert.equal(strip[0].device, undefined, 'this phone carries no device mark');
  assert.deepEqual(strip[1].device, {kind: 'desktop', number: 1, label: 'Mac mini'});
  assert.deepEqual(strip[2].device, {kind: 'laptop', number: 2, label: 'Air'});
  assert.deepEqual(stripTasks({delegations: [runs[2]], roster}, NOW), [], 'nothing open or recent: no strip');
  assert.equal(shortDuration(stripDuration(strip[1], NOW)), '2m');
  assert.equal(shortDuration(stripDuration(strip[2], NOW)), '5m');
  assert.equal(shortDuration(3_900_000), '1h 05m');
});

test('a project’s page shows only its own Tasks; a listed run takes the delegated list’s live status', () => {
  const live = parseDelegation({taskId: 'dg_00000001abcdef', title: 'Redesign settings', nodeId: 'mac-mini', status: 'completed', startedAtMs: NOW - 155_000,
    finishedAtMs: NOW - 5_000});
  const other = parseDelegation({taskId: 'dg_00000009abcdef', title: 'Not ours', nodeId: 'mac-mini', status: 'running', startedAtMs: NOW - 5_000});
  const project = parseProjectTasks({tasks: [{id: 'dg_00000001abcdef', kind: 'delegate', title: 'Redesign settings', prompt: 'Redesign the settings page',
    status: 'running', nodeId: 'mac-mini', startedAtMs: NOW - 155_000, updatedAtMs: NOW - 60_000}]});
  const strip = stripTasks({project, delegations: [live, other], restrict: true}, NOW);
  assert.deepEqual(strip.map(task => [task.id, task.status, task.prompt, task.taskId]),
    [['dg_00000001abcdef', 'done', 'Redesign the settings page', 'dg_00000001abcdef']]);
});

test('old backend: list and create degrade silently to projects kept on this phone, bound to their first conversation', async () => {
  let saved = null;
  const calls = [];
  const refuse = async (op, fields) => { calls.push([op, fields]); throw Object.assign(new Error('UNSUPPORTED_ACTION'), {code: 'UNSUPPORTED_ACTION'}); };
  const store = new ProjectsStore(refuse, {read: async () => saved, write: async json => { saved = json; }}, () => NOW, () => 'local-1');
  await store.refresh();
  assert.deepEqual(store.snapshot(), {projects: [], supported: false, loaded: true, failed: false}, 'no error is reported');
  const project = await store.create({name: 'Shop', icon: 'rocket'});
  assert.deepEqual([project.id, project.local, project.conversationId], ['local-1', true, '']);
  assert.equal(calls.length, 1, 'after the refusal the gateway is not asked again');
  await store.bindConversation('local-1', 'thread-9');
  assert.equal(store.snapshot().projects[0].conversationId, 'thread-9');
  assert.equal(parseLocalProjects(saved)[0].conversationId, 'thread-9', 'kept across restarts');
  assert.deepEqual(await store.tasks('local-1'), []);
  // A fresh store (an app restart) reads the saved projects back.
  const again = new ProjectsStore(refuse, {read: async () => saved, write: async () => {}}, () => NOW);
  await again.refresh();
  assert.deepEqual(again.snapshot().projects.map(item => item.name), ['Shop']);
});

test('new backend: list, create and tasks go through the projects action; a transient failure keeps the last list', async () => {
  const calls = [];
  let fail = false;
  const call = async (op, fields) => {
    calls.push([op, fields]);
    if (fail) throw Object.assign(new Error('BUSY'), {code: 'BUSY'});
    if (op === 'list') return {ok: true, projects: [row('a')]};
    if (op === 'create') return {ok: true, project: row('n', {name: fields.name, updatedAtMs: NOW})};
    if (op === 'tasks') return {ok: true, tasks: [{id: 't', kind: 'local', title: 'T', prompt: 'p', status: 'running', startedAtMs: NOW}]};
    return {};
  };
  const store = new ProjectsStore(call, {read: async () => null, write: async () => {}});
  await store.refresh();
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['a']);
  await store.create({name: 'New one', icon: 'book', defaultCwd: '~/x'});
  assert.deepEqual(calls[1], ['create', {name: 'New one', icon: 'book', defaultCwd: '~/x', paths: ['~/x']}]);
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['n', 'a']);
  assert.equal((await store.tasks('a'))[0].id, 't');
  assert.deepEqual(calls[2], ['tasks', {projectId: 'a', limit: 30}]);
  assert.deepEqual((await store.tasks(null)).length, 1);
  assert.deepEqual(calls[3], ['tasks', {projectId: null, limit: 30}]);
  fail = true;
  await store.refresh();
  assert.equal(store.snapshot().failed, true);
  assert.equal(store.snapshot().supported, true);
  assert.deepEqual(store.snapshot().projects.map(p => p.id), ['n', 'a']);
  assert.equal(localProject({name: ''}, NOW, 'l').name, 'Project');
});

test('pulse & triggers: parse defensively from broker summary and serialize back to exact projects/update schema', () => {
  const parsed = parseProject(row('p1', {
    pulse: {enabled: true, intervalMinutes: 30, quietHours: '23:00-08:00', lastPulseAtMs: NOW - 10_000},
    triggers: [
      {id: 'trg_a1b2c3d4', enabled: true, source: 'lark', appPackage: 'com.ss.android.lark', keywords: [' Release ', 'release', 'URGENT'],
        senderFilter: '海哥', cooldownSeconds: 120, respectQuietHours: true, instruction: '检查构建状态'},
      {source: 'github', appPackage: 'com.invalid.ignored', cooldownSeconds: 60, respectQuietHours: false},
      {source: 'unknown_source'},
    ],
    bufferedEventCount: 3,
  }));
  assert.deepEqual(parsed?.pulse, {enabled: true, intervalMinutes: 30, quietHours: '23:00-08:00', lastPulseAtMs: NOW - 10_000});
  assert.equal(parsed?.bufferedEventCount, 3);
  assert.equal(parsed?.triggers?.length, 2, 'invalid source is dropped');
  assert.deepEqual(parsed?.triggers?.[0].keywords, ['release', 'urgent']);
  assert.equal(parsed?.triggers?.[1].appPackage, undefined, 'appPackage ignored for non-notification sources');

  // Defaults and clamping.
  assert.deepEqual(parseBotPulse({intervalMinutes: 5, quietHours: 'bad'}), {enabled: false, intervalMinutes: 15, quietHours: '01:30-08:30'});
  assert.deepEqual(parseBotTriggers([{source: 'wechat', cooldownSeconds: 999999}]),
    [{enabled: true, source: 'wechat', cooldownSeconds: 86400, respectQuietHours: true}]);
  assert.deepEqual(parseKeywordsInput('发布，报错, 发布\nurgent'), ['发布', '报错', 'urgent']);

  // Draft hydration, dirty detection, and exact payload serialization.
  const draft = projectToUpdateDraft(parsed);
  assert.equal(projectUpdateDirty(parsed, draft), false);
  const edited = {
    ...draft,
    name: 'TomorrowSee',
    icon: 'rocket',
    defaultNodeId: '',
    defaultCwd: '/Users/haipro/workspace/tomorrowsee',
    pulse: {enabled: true, intervalMinutes: 15, quietHours: ''},
  };
  assert.equal(projectUpdateDirty(parsed, edited), true);
  assert.equal(validateProjectUpdate(edited), null);
  const payload = projectUpdatePayload(parsed.id, edited);
  assert.deepEqual(Object.keys(payload.pulse).sort(), ['enabled', 'intervalMinutes', 'quietHours'], 'pulse carries only broker-accepted keys');
  assert.equal(payload.defaultNodeId, null, 'cleared optional fields send null');
  assert.equal(payload.defaultCwd, '/Users/haipro/workspace/tomorrowsee');
  assert.equal(payload.systemPrompt, null);
});

test('validateProjectUpdate enforces ProjectSupervisorStore constraints', () => {
  const base = projectToUpdateDraft(parseProject(row('v1')));
  assert.equal(validateProjectUpdate(base), null);
  assert.equal(validateProjectUpdate({...base, name: '   '}), 'name');
  assert.equal(validateProjectUpdate({...base, defaultNodeId: 'Mac Mini!'}), 'nodeId');
  assert.equal(validateProjectUpdate({...base, defaultNodeId: 'mac-mini_01'}), null);
  assert.equal(validateProjectUpdate({...base, defaultCwd: 'relative/path'}), 'cwd');
  assert.equal(validateProjectUpdate({...base, defaultCwd: '/Users/haipro/app'}), null);
  assert.equal(validateProjectUpdate({...base, pulse: {...base.pulse, intervalMinutes: 5}}), 'pulseInterval');
  assert.equal(validateProjectUpdate({...base, pulse: {...base.pulse, quietHours: '25:00-08:00'}}), 'quietHours');
  assert.equal(validateProjectUpdate({...base, pulse: {...base.pulse, quietHours: ''}}), null);
  assert.equal(validateProjectUpdate({...base, triggers: [{enabled: true, source: 'github', appPackage: 'com.foo.bar', cooldownSeconds: 60, respectQuietHours: true}]}), 'triggerPackage');
  assert.equal(validateProjectUpdate({...base, triggers: [{enabled: true, source: 'notification', appPackage: 'not_a_pkg', cooldownSeconds: 60, respectQuietHours: true}]}), 'triggerPackage');
  assert.equal(validateProjectUpdate({...base, triggers: [{enabled: true, source: 'notification', appPackage: 'com.ss.android.lark', cooldownSeconds: 60, respectQuietHours: true}]}), null);
  assert.equal(validateProjectUpdate({...base, triggers: [{enabled: true, source: 'lark', cooldownSeconds: -1, respectQuietHours: true}]}), 'triggerCooldown');
});

test('ProjectsStore.update sends projects/update and refreshes local list', async () => {
  const calls = [];
  const call = async (op, fields) => {
    calls.push([op, fields]);
    if (op === 'list') return {ok: true, projects: [row('a', {pulse: {enabled: false, intervalMinutes: 60, quietHours: '01:30-08:30'}, triggers: []})]};
    if (op === 'update') return {ok: true, project: row('a', {...fields, updatedAtMs: NOW})};
    return {};
  };
  const store = new ProjectsStore(call, {read: async () => null, write: async () => {}});
  await store.refresh();
  const current = store.snapshot().projects[0];
  const updated = await store.update('a', {
    ...projectToUpdateDraft(current),
    name: 'TomorrowSee',
    icon: 'bolt',
    defaultNodeId: 'mac-mini',
    defaultCwd: '/Users/haipro/workspace/tomorrowsee',
    pulse: {enabled: true, intervalMinutes: 30, quietHours: '23:00-08:00'},
    triggers: [{enabled: true, source: 'lark', keywords: ['发布'], cooldownSeconds: 60, respectQuietHours: true}],
  });
  assert.equal(calls[1][0], 'update');
  assert.equal(calls[1][1].id, 'a');
  assert.deepEqual(calls[1][1].pulse, {enabled: true, intervalMinutes: 30, quietHours: '23:00-08:00'});
  assert.equal(updated.name, 'TomorrowSee');
  assert.equal(store.snapshot().projects[0].icon, 'bolt');
  assert.equal(store.snapshot().projects[0].pulse?.enabled, true);
  assert.equal(store.snapshot().projects[0].triggers?.length, 1);
});

test('multi-path paths: parses server paths, falls back to [defaultCwd] on old servers, saves and clears cleanly', async () => {
  // Server returns explicit paths array (deduped, any number) and derives defaultCwd from paths[0].
  const withPaths = parseProject(row('mp1', {
    paths: [' /Users/haipro/web ', '/Users/haipro/api', '/Users/haipro/web', '', 42],
  }));
  assert.deepEqual(withPaths?.paths, ['/Users/haipro/web', '/Users/haipro/api']);
  assert.equal(withPaths?.defaultCwd, '/Users/haipro/web');

  // Old server without `paths` falls back to `[defaultCwd]`.
  const legacy = parseProject(row('mp2', {defaultCwd: '/Users/haipro/legacy'}));
  assert.deepEqual(legacy?.paths, ['/Users/haipro/legacy']);
  assert.equal(legacy?.defaultCwd, '/Users/haipro/legacy');

  // Empty paths and no defaultCwd yields `paths: []` and no `defaultCwd`.
  const empty = parseProject(row('mp3', {paths: []}));
  assert.deepEqual(empty?.paths, []);
  assert.equal(empty?.defaultCwd, undefined);

  // No cap on how many paths a Bot has.
  const many = Array.from({length: 120}, (_, i) => `/Users/haipro/repo-${i}`);
  assert.equal(parseProjectPaths(many).length, 120);
  assert.equal(isValidAbsolutePath('/Users/haipro/app'), true);
  assert.equal(isValidAbsolutePath('relative/app'), false);

  // Validation enforces an absolute path on every entry, never a count.
  const base = projectToUpdateDraft(withPaths);
  assert.deepEqual(base.paths, ['/Users/haipro/web', '/Users/haipro/api']);
  assert.equal(base.defaultCwd, '/Users/haipro/web');
  assert.equal(validateProjectUpdate({...base, paths: ['/Users/haipro/web', 'bad/path']}), 'cwd');
  assert.equal(validateProjectUpdate({...base, paths: many}), null);

  // Saving multiple paths sends both `paths` and `defaultCwd: paths[0]`.
  const multiPayload = projectUpdatePayload('mp1', {
    ...base,
    paths: ['/Users/haipro/api', '/Users/haipro/web', '/Users/haipro/ios'],
    defaultCwd: '/Users/haipro/api',
  });
  assert.deepEqual(multiPayload.paths, ['/Users/haipro/api', '/Users/haipro/web', '/Users/haipro/ios']);
  assert.equal(multiPayload.defaultCwd, '/Users/haipro/api');

  // Clearing all paths sends `paths: []` and `defaultCwd: null`.
  const clearedDraft = {...base, paths: [], defaultCwd: ''};
  assert.equal(projectUpdateDirty(withPaths, clearedDraft), true);
  assert.equal(validateProjectUpdate(clearedDraft), null);
  const clearedPayload = projectUpdatePayload('mp1', clearedDraft);
  assert.deepEqual(clearedPayload.paths, []);
  assert.equal(clearedPayload.defaultCwd, null);

  // Local store update also persists multi-path and empty clearing.
  let savedJson = null;
  const localStore = new ProjectsStore(null, {read: async () => savedJson, write: async json => { savedJson = json; }}, () => NOW, () => 'local-mp');
  const created = await localStore.create({name: 'Dual', paths: ['/Users/haipro/web', '/Users/haipro/api']});
  assert.deepEqual(created.paths, ['/Users/haipro/web', '/Users/haipro/api']);
  assert.equal(created.defaultCwd, '/Users/haipro/web');
  const clearedLocal = await localStore.update('local-mp', {...projectToUpdateDraft(created), paths: [], defaultCwd: ''});
  assert.deepEqual(clearedLocal.paths, []);
  assert.equal(clearedLocal.defaultCwd, undefined);
});

test('no count caps on triggers or keywords: parse, validate and serialize keep every one', () => {
  const keywords = Array.from({length: 150}, (_, i) => `kw${i}`);
  assert.equal(parseKeywordsInput(keywords.join(',')).length, 150);
  const triggers = Array.from({length: 240}, (_, i) => ({id: `t${i}`, source: 'custom', keywords, cooldownSeconds: 0}));
  const parsed = parseBotTriggers(triggers);
  assert.equal(parsed.length, 240);
  assert.equal(parsed[239].keywords?.length, 150);
  const base = projectToUpdateDraft(parseProject(row('caps', {})));
  assert.equal(validateProjectUpdate({...base, triggers: parsed}), null);
  const payload = projectUpdatePayload('caps', {...base, triggers: parsed});
  assert.equal(payload.triggers.length, 240);
  assert.equal(payload.triggers[0].keywords.length, 150);
  // Single-field validity still holds.
  assert.equal(validateProjectUpdate({...base, triggers: [{...parsed[0], keywords: ['x'.repeat(61)]}]}), 'triggerKeywords');
});

test('githubRepos: parsed defensively, validated, and sent only to systems that know the field', async () => {
  const {parseProject, projectToUpdateDraft, projectUpdatePayload, validateProjectUpdate, isValidGithubRepo, normalizeGithubRepos} =
    await import('./projects.ts');
  const base = {id: 'proj_0123456789abcdef', name: 'Bot', conversationId: 'c', createdAtMs: 1, updatedAtMs: 2};
  const known = parseProject({...base, githubRepos: [' programmerguys/haipro-os ', 'PROGRAMMERGUYS/haipro-os', 'bad', '../x', 'Taku-OS/taku-os', 7]});
  assert.deepEqual(known.githubRepos, ['programmerguys/haipro-os', 'Taku-OS/taku-os']);
  assert.equal(parseProject(base).githubRepos, undefined, 'an older system has no field');
  for (const good of ['programmerguys/gongbi-next', 'a/b', 'my.org/repo_name-2']) assert.ok(isValidGithubRepo(good), good);
  for (const bad of ['', 'owner', 'a/b/c', './x', 'x/..', 'own er/x', `a/${'x'.repeat(140)}`]) assert.ok(!isValidGithubRepo(bad), bad);
  // No cap on how many repositories a Bot watches; format checks and case-insensitive dedupe still hold.
  assert.equal(normalizeGithubRepos(Array.from({length: 120}, (_, i) => `o/r${i}`)).length, 120);
  assert.deepEqual(normalizeGithubRepos(['o/r', 'O/R', 'bad']), ['o/r']);

  const draft = projectToUpdateDraft(known);
  assert.deepEqual(projectUpdatePayload(base.id, draft).githubRepos, ['programmerguys/haipro-os', 'Taku-OS/taku-os']);
  assert.deepEqual(projectUpdatePayload(base.id, {...draft, githubRepos: []}).githubRepos, [], 'clearing is sent to a system that knows it');
  const legacy = projectToUpdateDraft(parseProject(base));
  assert.equal('githubRepos' in projectUpdatePayload(base.id, legacy), false, 'an older system is never sent an unknown field');
  assert.deepEqual(projectUpdatePayload(base.id, {...legacy, githubRepos: ['o/r']}).githubRepos, ['o/r']);
  assert.equal(validateProjectUpdate({...draft, githubRepos: ['nope']}), 'githubRepo');
  assert.equal(validateProjectUpdate({...draft, githubRepos: Array.from({length: 120}, (_, i) => `o/r${i}`)}), null);
  assert.equal(projectUpdatePayload(base.id, {...draft, githubRepos: Array.from({length: 120}, (_, i) => `o/r${i}`)}).githubRepos.length, 120);
  assert.equal(validateProjectUpdate(draft), null);
});
