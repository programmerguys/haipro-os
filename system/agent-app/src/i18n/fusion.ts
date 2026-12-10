// SPDX-License-Identifier: Apache-2.0
import type {Language} from './index';

/**
 * Copy for the Fusion -1 page (src/fusion/page): the run strip, the four tabs, Apps, Saved and Settings. The Chinese
 * follows the design board's wording (刘海, 收藏, 等你 / 在跑 / 完成); the English follows the app's own (the notch,
 * Tako for the assistant, Taku for the product). A line states what the phone really does: where the board promised
 * something this build does not do (a daily digest, a wake word), the copy says what happens instead.
 */
const en = {
  // Tabs.
  tabChat: 'Chat', tabApps: 'Apps', tabSaved: 'Saved', tabSettings: 'Settings', tabsLabel: 'Sections of this page',
  // Run strip.
  stateNeeds: 'Needs you', stateRunning: 'Running', stateDone: 'Done', stateFailed: 'Didn’t finish',
  thisPhone: 'This phone', defaultAgent: 'Tako', view: 'View', more: '{count} more',
  stripLabel: 'Tasks, {count}', stripExpand: 'Show more', stripCollapse: 'Show fewer',
  answering: 'Sending your answer', answerFailed: 'Didn’t go through. Tap again.',
  stepsLabel: 'Step {current} of {total}',
  // Apps.
  appsTitle: 'Apps', appsSub: 'Made in Taku', appsMake: 'Say it, make one', appUpdated: 'Updated {when}',
  appsUnreadable: 'The list of apps can’t be read right now.', appOpenFailed: 'This app couldn’t be opened.',
  // Saved.
  savedTitle: 'Saved', savedSub: 'Notebook · on this phone only', savedSearch: 'Search saved items',
  savedEmpty: 'Nothing saved yet. Select text or share to Taku, and it is kept here.',
  savedAbsent: 'This phone’s Taku has no saved items yet.',
  savedNoMatch: 'Nothing matches “{query}”.', savedFailed: 'Couldn’t read your saved items. Tap to try again.',
  savedOpenLink: 'Open link', savedLinkFailed: 'The link couldn’t be opened.', savedCut: 'Only the beginning was kept when it was saved.',
  savedTextFailed: 'The full text couldn’t be read. This is its beginning.',
  savedNoOpen: 'This version can’t open the original from here yet.', savedInNotebook: 'The original is in Notebook.',
  savedNotebookMissing: 'Notebook’s screenshots couldn’t be read this time.',
  savedClear: 'Clear search',
  kindText: 'Text', kindLink: 'Link', kindFile: 'File', kindImage: 'Image', kindScreen: 'Screenshot', notebook: 'Notebook',
  // Settings.
  metricReleased: 'LET THROUGH TODAY', metricReleasedUnit: 'times', metricSilenced: 'KEPT QUIET TODAY', metricSilencedUnit: 'items',
  rulesHead: 'WHO MAY INTERRUPT ME',
  rulesNone: 'No rules yet. Tell Taku one, such as “wake me when my manager mentions me”.',
  modeWake: 'Wakes Tako, who tells you in one line', modeInject: 'Silent; rides along with your next message',
  modeRecord: 'Recorded only', modeDrop: 'Muted, nothing kept',
  restTitle: 'Everything else',
  presetSilent: 'Quiet', presetSilentSub: 'No sound, recorded only',
  presetContext: 'In chat', presetContextSub: 'No sound; what matters rides along with your next message',
  presetWake: 'Wake me', presetWakeSub: 'What matters wakes Tako to tell you',
  presetCustom: 'Custom', presetCustomSub: 'Follows the configuration you wrote',
  budgetTitle: 'Interruption budget', budgetSub: 'Most times an hour the notch may grow into text',
  budgetValue: '{count} times', budgetOne: 'Once', budgetNone: 'No limit',
  budgetFixed: 'Most times an hour the notch may grow into text. This version can’t change it here.',
  longTasksTitle: 'Long tasks on the notch', longTasksSub: 'After you leave the conversation and it has run over {seconds} s',
  longTasksSubPlain: 'While a task keeps running after you leave its conversation',
  longTasksFixed: 'After you leave the conversation and it has run over {seconds} s. Always on in this version.',
  longTasksFixedPlain: 'While a task keeps running after you leave its conversation. Always on in this version.',
  notchAbsent: 'The notch task states are not on this phone yet',
  wakeWordTitle: 'Always listen for a wake word', wakeWordAbsent: 'This version has no wake word. Tako never listens on its own.',
  settingsAbsent: 'This phone’s Taku does not have these settings yet.',
  setStale: 'It was just changed elsewhere. Showing the latest; tap again.', setUnavailable: 'This can’t be changed on this phone right now.',
  setOffline: 'Taku isn’t reachable. Try again in a moment.', setFailed: 'It didn’t change. Put back as it was.',
  choose: 'Choose',
};

const zh: typeof en = {
  tabChat: '聊天', tabApps: '应用', tabSaved: '收藏', tabSettings: '设置', tabsLabel: '这一页的分区',
  stateNeeds: '等你', stateRunning: '在跑', stateDone: '完成', stateFailed: '没做完',
  thisPhone: '本机', defaultAgent: 'Taku', view: '查看', more: '还有 {count} 件',
  stripLabel: '运行状态，{count} 件', stripExpand: '展开', stripCollapse: '收起',
  answering: '正在提交', answerFailed: '没送到，再点一次',
  stepsLabel: '第 {current} 步，共 {total} 步',
  appsTitle: '应用', appsSub: '在 Taku 里做出来的', appsMake: '说一句，做一个', appUpdated: '更新于 {when}',
  appsUnreadable: '应用列表暂时读不到。', appOpenFailed: '这个应用没打开。',
  savedTitle: '收藏', savedSub: 'Notebook · 只在本机', savedSearch: '搜索收藏',
  savedEmpty: '还没有收藏。选中文字或分享给 Taku，就存在这里。',
  savedAbsent: '这台手机的 Taku 还没有收藏。',
  savedNoMatch: '没有找到「{query}」。', savedFailed: '没读到收藏，点这里再试。',
  savedOpenLink: '打开链接', savedLinkFailed: '链接没打开。', savedCut: '存的时候只留了开头的一部分。',
  savedTextFailed: '全文没读到，这是它的开头。',
  savedNoOpen: '这一版还不能从这里打开原件。', savedInNotebook: '原图在 Notebook 里。',
  savedNotebookMissing: 'Notebook 的截图这次没读到。',
  savedClear: '清除搜索',
  kindText: '文字', kindLink: '链接', kindFile: '文件', kindImage: '图片', kindScreen: '截图', notebook: 'Notebook',
  metricReleased: '今天放行', metricReleasedUnit: '次', metricSilenced: '今天静默', metricSilencedUnit: '条',
  rulesHead: '谁可以打断我',
  rulesNone: '还没有规则。跟 Taku 说一句，比如「老板 @ 我就叫我」。',
  modeWake: '命中就叫醒 Taku，一行告诉你', modeInject: '不响，随下一条消息带上',
  modeRecord: '只记录', modeDrop: '静音，不留内容',
  restTitle: '其余全部',
  presetSilent: '静默', presetSilentSub: '不响，只记录',
  presetContext: '进对话', presetContextSub: '不响，重要的随下一条消息带上',
  presetWake: '叫我', presetWakeSub: '重要的会叫醒 Taku 来告诉你',
  presetCustom: '自定义', presetCustomSub: '按你写的配置走',
  budgetTitle: '打断预算', budgetSub: '刘海每小时最多长字',
  budgetValue: '{count} 次', budgetOne: '1 次', budgetNone: '不限',
  budgetFixed: '刘海每小时最多长字，这一版还不能在这里改',
  longTasksTitle: '长任务上刘海', longTasksSub: '离开对话且跑超 {seconds} 秒',
  longTasksSubPlain: '离开对话后还在跑的任务',
  longTasksFixed: '离开对话且跑超 {seconds} 秒，这一版一直开着',
  longTasksFixedPlain: '离开对话后还在跑的任务，这一版一直开着',
  notchAbsent: '这台手机还没装上刘海任务状态',
  wakeWordTitle: '唤醒词常听', wakeWordAbsent: '这一版没有唤醒词，Taku 不会自己一直听。',
  settingsAbsent: '这台手机的 Taku 还没带上这些设置。',
  setStale: '别处刚改过，已换成最新的，再点一次。', setUnavailable: '这台手机现在改不了这一项。',
  setOffline: '没连上 Taku，稍后再试。', setFailed: '没改成，已恢复原样。',
  choose: '选择',
};

export type FusionText = typeof en;
export const fusionTextFor = (language: Language): FusionText => language === 'zh' ? zh : en;

/** Fills `{name}` placeholders; a missing value leaves the placeholder visible rather than printing `undefined`. */
export function fill(template: string, values: Record<string, string | number>): string {
  return template.replace(/\{([a-z]+)\}/gi, (whole, name: string) => name in values ? String(values[name]) : whole);
}
