// SPDX-License-Identifier: Apache-2.0
/**
 * The design board's sample content for the five -1 page frames (docs/fusion/board/frames `d1`–`d4`, `e4`), as the
 * data the page really reads: a `haipro.fusion-feed/1` snapshot, a `haipro.fusion-rules/1` answer, a saved list page.
 * Only the shots (FusionPageShot) and node tests use it; nothing the phone ships imports this file. No React import.
 */
import type {FusionSnapshot, FusionTask} from '../../feed';
import type {RulesModel} from '../../rules.ts';
import type {SavedItem} from '../../saved.ts';
import type {FusionColorName} from '../../tokens.ts';
import type {PageIconName} from '../pageIcons.ts';

/** The board's clock: 16:24 on the review day, local time. */
export const SHOT_NOW = new Date(2026, 11, 10, 16, 24, 0).getTime();
const MIN = 60_000;

const task = (id: string, state: FusionTask['state'], nodeLabel: string, agent: string, title: string, minutesAgo: number, extra: Partial<FusionTask> = {}): FusionTask => ({
  id, source: nodeLabel ? 'delegate' : 'task', state, title, origin: {node: nodeLabel ? nodeLabel.toLowerCase().replace(/\s+/g, '-') : 'local', nodeLabel, agent},
  threadId: null, startedAt: SHOT_NOW - minutesAgo * MIN, updatedAt: SHOT_NOW - minutesAgo * MIN, progress: null, needs: null, result: null,
  ack: false, tracked: false, hidden: false, ...extra,
});

const NEEDS = task('dlg-148', 'needs', 'Mac mini', 'Claude', '推送 PR #148', 9, {
  needs: {askId: 'q-19', text: '推送到 PR #148？', answerable: true, options: [{id: 'approve', label: '批准', primary: true}, {id: 'reject', label: '拒绝'}]},
});
const Q4 = task('dlg-q4', 'running', 'MacBook Air', 'Claude', '整理 Q4 复盘', 6, {progress: {done: 2, total: 5}});
const NOTICE = task('dlg-notice', 'running', 'Mac mini', 'Codex', '重写任务通知', 3, {progress: {done: 1, total: 5}});
const DIGEST = task('task-digest', 'running', '', '', '汇总今天的通知', 8, {progress: {done: 3, total: 5}});
const TESTS = task('dlg-tests', 'done', 'Mac mini', 'Claude', '修好 3 个测试', 2, {result: {text: '3 个测试已修好。'}});

const snapshot = (tasks: FusionTask[]): FusionSnapshot => ({seq: 1, at: SHOT_NOW, boot: 'shot', tasks});

/** Frames d1–d4: one ask and one running task (two rows, collapsed). */
export const SNAPSHOT_TWO = snapshot([NEEDS, Q4]);
/** Frame e4: the expanded strip's five rows. */
export const SNAPSHOT_FIVE = snapshot([NEEDS, NOTICE, Q4, DIGEST, TESTS]);
/** More than the strip holds: five rows and "3 more". */
export const SNAPSHOT_EIGHT = snapshot([NEEDS, NOTICE, Q4, DIGEST, TESTS,
  task('dlg-a', 'running', 'Mac mini', 'Claude', '给评审稿配图', 12), task('dlg-b', 'running', 'MacBook Air', 'Codex', '跑一遍回归', 14),
  task('task-c', 'needs', '', '', '发日报', 4, {needs: {askId: 'q-20', text: '日报发给谁？', answerable: false, options: []}})]);
export const SNAPSHOT_ONE = snapshot([Q4]);
export const SNAPSHOT_FAILED = snapshot([task('dlg-f', 'failed', 'Mac mini', 'Claude', '同步上游', 5)]);
export const SNAPSHOT_NONE = snapshot([]);

export interface ShotApp {id: string; title: string; sub: string; icon: PageIconName; tone: FusionColorName}
export const SHOT_APPS: ShotApp[] = [
  {id: 'ledger', title: '记账本', sub: '扫小票，自动归类', icon: 'data', tone: 'sand'},
  {id: 'habits', title: '习惯打卡', sub: '连续 11 天', icon: 'check', tone: 'sage'},
  {id: 'trip', title: '旅行清单', sub: '京都 · 3 月', icon: 'calendar', tone: 'mist'},
  {id: 'reading', title: '读书摘录', sub: '收藏里的 42 条', icon: 'bookmark', tone: 'lavender'},
  {id: 'board', title: '评审白板', sub: '和 Ricky 共用', icon: 'pencil', tone: 'peach'},
];

const saved = (id: string, kind: SavedItem['kind'], title: string, source: string, savedAt: number, extra: Partial<SavedItem> = {}): SavedItem =>
  ({id, kind, title, preview: '', note: '', url: '', source, savedAt, cut: false, ...extra});

export const SHOT_SAVED: SavedItem[] = [
  saved('s-0000000000000001', 'text', 'It waits until you reach for it, answers in place, and then gets out of the way.', '浏览器', SHOT_NOW - 20_000,
    {preview: 'It waits until you reach for it, answers in place, and then gets out of the way.'}),
  saved('s-0000000000000002', 'link', 'Quiet software', '浏览器', new Date(2026, 11, 10, 16, 20).getTime(), {url: 'https://example.com/essays/quiet-software'}),
  saved('n-3', 'notebook', '鲤鱼门望京店 · 周六 19:30 · 6 人位', '微信', new Date(2026, 11, 10, 15, 2).getTime()),
  saved('s-0000000000000004', 'file', 'Fusion Mode 评审稿 v2', '飞书', new Date(2026, 11, 9, 11, 0).getTime()),
];

export const SHOT_RULES: RulesModel = {
  available: true, revision: 7,
  rules: [
    {id: 'boss-mentions', label: '老板 @ 我', enabled: true, mode: 'wake_agent', match: '飞书 · 老板'},
    {id: 'family-mentions', label: '家人群 @ 我', enabled: true, mode: 'wake_agent', match: '微信 · 家人群'},
  ],
  rest: 'silent', today: {released: 2, silenced: 37},
  budget: {hourLimit: 2, writable: true, source: 'settings'}, longTasks: {enabled: true, writable: true, afterMs: 20_000}, wakeWord: {enabled: false, writable: true},
};

/**
 * What a real build answers today: the notch is on the phone and reports its limit, but keeps no user settings, and
 * there is no wake word.
 */
export const SHOT_RULES_TODAY: RulesModel = {
  ...SHOT_RULES, budget: {hourLimit: 2, writable: false, source: 'notch'}, longTasks: {enabled: true, writable: false, afterMs: 20_000},
  wakeWord: {enabled: false, writable: false},
};

/** The same on a phone without the notch at all. */
export const SHOT_RULES_BARE: RulesModel = {
  ...SHOT_RULES_TODAY, budget: {hourLimit: 2, writable: false, source: 'default'}, longTasks: {enabled: true, writable: false, afterMs: null},
};
