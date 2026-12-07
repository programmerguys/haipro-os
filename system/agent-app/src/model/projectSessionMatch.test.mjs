import test from 'node:test';
import assert from 'node:assert/strict';
import {
  groupExternalSessionsByProject, homeOf, matchExternalSessionToProject, mergeProjectTopTasks, normalizePosixPath, pathContains,
} from './projectSessionMatch.ts';
import {parseExternalSession, parseSessionList} from './externalSessions.ts';
import {parseProjectTasks} from './projects.ts';

const NOW = 1_765_000_000_000;
const project = (id, defaultCwd, fields = {}) => ({id, name: `Project ${id}`, icon: 'code', conversationId: `conv-${id}`, archived: false,
  runningTaskCount: 0, createdAtMs: NOW - 100_000, updatedAtMs: NOW - 50_000, ...(defaultCwd === undefined ? {} : {defaultCwd}), ...fields});
const session = (id, fields = {}) => parseExternalSession({nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 't3', sessionId: id,
  title: `Session ${id}`, updatedAtMs: NOW - 1_000, ...fields});

const OS = project('os', '/Users/haipro/haipro-os');
const RENMA = project('renma', '/Users/haipro/renma/');
const IOS = project('ios', '/Users/haipro/renma/ios');
const PROJECTS = [OS, RENMA, IOS];
const matchId = (fields, projects = PROJECTS, options) => matchExternalSessionToProject(session('s', fields), projects, options)?.id ?? null;

test('the scan carries cwd and projectId through, and leaves them out when absent', () => {
  const row = session('a', {cwd: '/Users/haipro/haipro-os\u0007', projectId: 'os'});
  assert.equal(row.cwd, '/Users/haipro/haipro-os');
  assert.equal(row.projectId, 'os');
  const bare = session('b');
  assert.equal('cwd' in bare, false);
  assert.equal('projectId' in bare, false);
});

test('normalizePosixPath: slashes, dot segments, trailing slash, ~ and relative paths', () => {
  assert.equal(normalizePosixPath('/Users/haipro/haipro-os/'), '/Users/haipro/haipro-os');
  assert.equal(normalizePosixPath('  //Users//haipro///haipro-os//  '), '/Users/haipro/haipro-os');
  assert.equal(normalizePosixPath('/Users/haipro/./renma/ios/../'), '/Users/haipro/renma');
  assert.equal(normalizePosixPath('/../..'), '/');
  assert.equal(normalizePosixPath('/'), '/');
  assert.equal(normalizePosixPath('~/work/shop', '/Users/haipro'), '/Users/haipro/work/shop');
  assert.equal(normalizePosixPath('~', '/home/me/'), '/home/me');
  assert.equal(normalizePosixPath('~/work/shop'), '', 'no home to expand against');
  assert.equal(normalizePosixPath('work/shop'), '');
  assert.equal(normalizePosixPath(''), '');
  assert.equal(normalizePosixPath(null), '');
  assert.equal(normalizePosixPath(42), '');
});

test('homeOf and pathContains respect segment boundaries', () => {
  assert.equal(homeOf('/Users/haipro/renma'), '/Users/haipro');
  assert.equal(homeOf('/home/me'), '/home/me');
  assert.equal(homeOf('/root/x'), '/root');
  assert.equal(homeOf('/opt/repo'), '');
  assert.equal(pathContains('/a/b', '/a/b'), true);
  assert.equal(pathContains('/a/b', '/a/b/c'), true);
  assert.equal(pathContains('/a/b', '/a/bc'), false);
  assert.equal(pathContains('/a/b/c', '/a/b'), false);
  assert.equal(pathContains('', '/a'), false);
});

test('exact match, trailing slashes on either side', () => {
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os'}), 'os');
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os/'}), 'os');
  assert.equal(matchId({cwd: '/Users/haipro/renma'}), 'renma', 'the project wrote a trailing slash');
});

test('a sub-directory or a worktree inside the repository joins the parent project', () => {
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os/.tmp-verify/wt-v2-phase2-cwd-match'}), 'os');
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os/system/agent-app/src'}), 'os');
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os/.tmp-verify/wt-x/../wt-y/'}), 'os');
});

test('a sibling directory sharing a name prefix is not a match', () => {
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os-old'}), null);
  assert.equal(matchId({cwd: '/Users/haipro/renma-wt-base'}), null);
  assert.equal(matchId({cwd: '/Users/haipro'}), null, 'a parent of the project is not inside it');
});

test('several projects contain the path: the deepest defaultCwd wins, whatever the list order', () => {
  assert.equal(matchId({cwd: '/Users/haipro/renma/ios/Packages/Kit'}), 'ios');
  assert.equal(matchId({cwd: '/Users/haipro/renma/ios'}), 'ios');
  assert.equal(matchId({cwd: '/Users/haipro/renma/server'}), 'renma');
  assert.equal(matchId({cwd: '/Users/haipro/renma/ios/x'}, [IOS, RENMA, OS]), 'ios');
  assert.equal(matchId({cwd: '/Users/haipro/renma/ios/x'}, [RENMA, IOS]), 'ios');
});

test('two projects on the same directory: the one pinned to the session’s computer, then the most recent', () => {
  const laptop = project('laptop', '/Users/haipro/shop', {defaultNodeId: 'macbook', updatedAtMs: NOW});
  const mini = project('mini', '/Users/haipro/shop', {defaultNodeId: 'mac-mini', updatedAtMs: NOW - 90_000});
  assert.equal(matchId({cwd: '/Users/haipro/shop/web'}, [laptop, mini]), 'mini');
  assert.equal(matchId({cwd: '/Users/haipro/shop/web', nodeId: 'macbook'}, [mini, laptop]), 'laptop');
  const older = project('older', '/Users/haipro/shop', {updatedAtMs: NOW - 90_000});
  const newer = project('newer', '/Users/haipro/shop/', {updatedAtMs: NOW});
  assert.equal(matchId({cwd: '/Users/haipro/shop'}, [older, newer]), 'newer');
  assert.equal(matchId({cwd: '/Users/haipro/shop'}, [newer, older]), 'newer');
});

test('an explicit projectId wins over cwd; an unknown or archived one falls back to cwd', () => {
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os', projectId: 'renma'}), 'renma');
  assert.equal(matchId({projectId: 'ios'}), 'ios', 'no cwd needed when filed');
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os', projectId: 'deleted'}), 'os');
  const archived = project('gone', '/Users/haipro/gone', {archived: true});
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os', projectId: 'gone'}, [...PROJECTS, archived]), 'os');
  assert.equal(matchId({cwd: '/Users/haipro/gone/x'}, [...PROJECTS, archived]), null, 'archived projects never match by directory');
});

test('no cwd, a relative cwd, or no containing project: Single Chat (null)', () => {
  assert.equal(matchId({}), null);
  assert.equal(matchId({cwd: ''}), null);
  assert.equal(matchId({cwd: 'haipro-os/src'}), null);
  assert.equal(matchId({cwd: '/opt/elsewhere'}), null);
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os'}, []), null);
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os'}, [project('none', undefined), project('rel', 'work/x')]), null,
    'projects without a usable directory never match');
});

test('a project rooted at / never swallows everything; a deeper project still wins', () => {
  assert.equal(matchId({cwd: '/opt/repo'}, [project('root', '/')]), null);
  assert.equal(matchId({cwd: '/Users/haipro/haipro-os/x'}, [project('root', '/'), OS]), 'os');
});

test('~ in a project directory expands to the session’s own home, or to the one given', () => {
  const shop = project('shop', '~/work/shop');
  assert.equal(matchId({cwd: '/Users/haipro/work/shop/web'}, [shop]), 'shop');
  assert.equal(matchId({cwd: '/home/dev/work/shop'}, [shop]), 'shop');
  assert.equal(matchId({cwd: '/opt/work/shop'}, [shop]), null, 'no home in the session path to expand against');
  assert.equal(matchId({cwd: '/opt/work/shop'}, [shop], {home: '/opt'}), 'shop');
  assert.equal(matchId({cwd: '/Users/haipro/work/shop-old'}, [shop]), null);
});

test('groupExternalSessionsByProject: one group per matched project plus null, list order kept, duplicates once', () => {
  const sessions = parseSessionList({sessions: [
    {nodeId: 'mac-mini', originSource: 't3', sessionId: 'a', title: 'wt', cwd: '/Users/haipro/haipro-os/.tmp-verify/wt-a'},
    {nodeId: 'mac-mini', originSource: 'codex', sessionId: 'b', title: 'ios', cwd: '/Users/haipro/renma/ios/App'},
    {nodeId: 'mac-mini', originSource: 'claude', sessionId: 'c', title: 'loose'},
    {nodeId: 'mac-mini', originSource: 'claude', sessionId: 'd', title: 'os root', cwd: '/Users/haipro/haipro-os'},
    {nodeId: 'mac-mini', originSource: 't3', sessionId: 'e', title: 'filed', cwd: '/tmp/x', projectId: 'renma'},
    {nodeId: 'mac-mini', originSource: 't3', sessionId: 'f', title: 'elsewhere', cwd: '/opt/other'},
  ]});
  const groups = groupExternalSessionsByProject([...sessions, sessions[0]], PROJECTS);
  const ids = map => Object.fromEntries([...map].map(([key, rows]) => [String(key), rows.map(row => row.sessionId)]));
  assert.deepEqual(ids(groups), {os: ['a', 'd'], ios: ['b'], null: ['c', 'f'], renma: ['e']});
  assert.equal(groups.has('missing'), false);
  assert.equal(groupExternalSessionsByProject([], PROJECTS).size, 0);
  assert.deepEqual(ids(groupExternalSessionsByProject(sessions, [])), {null: ['a', 'b', 'c', 'd', 'e', 'f']});
});

test('mergeProjectTopTasks: adopted sessions already listed count once; imported rows only in the full list', () => {
  const tasks = parseProjectTasks({tasks: [
    {id: 'dg_0123456789abcdef', kind: 'remote_delegate', title: 'Running fix', status: 'running', nodeId: 'mac-mini', startedAtMs: NOW - 60_000, updatedAtMs: NOW},
    {id: 'dg_fedcba9876543210', kind: 'imported', title: 'Adopted', status: 'completed', nodeId: 'mac-mini', startedAtMs: NOW - 50_000, updatedAtMs: NOW - 40_000},
  ]});
  const adopted = session('adopted', {cwd: '/Users/haipro/haipro-os', adoptedTaskId: 'dg_fedcba9876543210', updatedAtMs: NOW - 40_000});
  const fresh = session('fresh', {cwd: '/Users/haipro/haipro-os/wt', updatedAtMs: NOW - 10_000});
  const all = mergeProjectTopTasks(tasks, [adopted, fresh, fresh], false);
  assert.deepEqual(all.map(task => task.id), [`imported:${fresh.key}`, 'dg_fedcba9876543210', 'dg_0123456789abcdef'],
    'the All Tasks order: newest activity (start or end) first, the adopted session only as its Task');
  assert.equal(all[0].origin, 'imported');
  assert.equal(all[0].session.key, fresh.key);
  const active = mergeProjectTopTasks(tasks, [adopted, fresh], true);
  assert.deepEqual(active.map(task => task.id), ['dg_0123456789abcdef'], 'the strip keeps open work only');
  assert.deepEqual(mergeProjectTopTasks([], [], false), []);
  const orphan = session('orphan', {adoptedTaskId: 'dg_00000000aaaaaaaa'});
  assert.deepEqual(mergeProjectTopTasks([], [orphan], false).map(task => task.id), [`imported:${orphan.key}`],
    'adopted into a Task the project does not list yet: still shown');
});

test('end to end: a project’s page gets its own matched sessions merged into its Task list', () => {
  const sessions = [
    session('wt', {cwd: '/Users/haipro/haipro-os/.tmp-verify/wt-v2', updatedAtMs: NOW - 5_000}),
    session('other', {cwd: '/Users/haipro/renma'}),
  ];
  const groups = groupExternalSessionsByProject(sessions, PROJECTS);
  const rows = mergeProjectTopTasks([], groups.get('os') ?? [], false);
  assert.deepEqual(rows.map(task => task.title), ['Session wt']);
});
