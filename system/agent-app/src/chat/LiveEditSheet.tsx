import React, {useEffect, useEffectEvent, useState} from 'react';
import {BackHandler, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import type {StripTask} from '../model/projects';
import {RoundButton} from './ChatOverlays';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {statusWord} from './TopTaskStrip';
import {
  bindPair, changeSelection, displaySettings, editCapId, initialOptions, initialSelection, prepareEdit, previewField, reconcileEditor, scopedRuns, writeEdit,
  type EditClient, type EditOptions, type LiveRun, type Plan, type Registry, type TaskDefinition,
} from './liveEditModel';

type Language = 'zh' | 'en';
export interface LiveEditSheetProps {
  tasks: readonly StripTask[];
  initialTask?: StripTask;
  activeThreadId?: string;
  language: Language;
  onClose: () => void;
  onGroupCreated?: (id: string) => void;
  onGroups?: () => void;
}

const client: EditClient = async <T,>(op: string, args?: Record<string, unknown>) =>
  (await import('../native/liveCapability')).liveCap<T>(op, args);
const requestId = async () => (await import('../native/agent')).newRequestId();

type Data = {registry: Registry; items: LiveRun[]; available: Set<string>};
async function fetchData(): Promise<Data> {
  const {operations} = await client<{operations: {method: string; available: boolean}[]}>('describe');
  const available = new Set(operations.filter(item => item.available).map(item => item.method.replace(/^livecap\//, '')));
  const registry = await client<Registry>('status');
  const items: LiveRun[] = [];
  if (available.has('list')) {
    for (let offset = 0; offset < 100; offset += 50) {
      const page = await client<{items: LiveRun[]; hasMore: boolean}>('list', {type: 'task', limit: 50, offset});
      items.push(...page.items);
      if (!page.hasMore) break;
    }
  }
  return {registry, items, available};
}

const labels = {
  zh: {
    title: '修改这里', close: '关闭', upgrade: '本机尚未支持这项修改', refreshing: '正在读取当前版本…', retry: '刷新',
    detail: '任务详情', compare: '组合任务', choose: '选择两个独立回合', policy: '完成时', result: '比较范围',
    elapsed: '用时', compact: '精简', progress: '进度', all: '全部结论', differences: '只看差异', display: '详情显示',
    inherit: '各自提醒', defer: '等待汇总', same: '同一回合不能重复选择。', stale: '任务或版本已变化，请刷新后重试。',
    unavailable: '缺少独立回合', loading: '处理中…', trial: '试用预览', cancel: '退出预览', save: '保存到同类任务',
    saved: '已保存修改。', undo: '撤回上次修改', disable: '停用', enable: '启用', active: '已启用', inactive: '已停用',
    explain: '查看规则', collapse: '收起规则', installed: '当前版本', noVersion: '尚未安装', preview: '本次预览',
    empty: '当前列表没有可核实的本机任务。', bind: '用于这两项', created: '组合已创建。', groups: '我的组合',
    scope: '保存只更新任务动作。选择两项并应用后才会创建组合。', scopeOne: '保存后，所有兼容的任务详情都会采用同一显示方式。',
    why: '等两个任务结束后核对完整结果。需要确认或失败时仍按原方式提醒。', tryInfo: '试用只显示预览，不会执行操作。',
    previewOff: '关闭后保留原任务和历史结果。', chooseAgain: '任务范围已变化，请重新选择。', report: '提交结果待核实，请刷新。',
    unchanged: '已是当前设置', unknown: '未提供', reason: '未能完成', compareMissing: '本机当前不支持创建组合。',
  },
  en: {
    title: 'Edit here', close: 'Close', upgrade: 'This device does not support this change yet.', refreshing: 'Reading the current version…', retry: 'Refresh',
    detail: 'Task details', compare: 'Combine tasks', choose: 'Choose two independent runs', policy: 'On completion', result: 'Compare',
    elapsed: 'Time', compact: 'Compact', progress: 'Progress', all: 'All findings', differences: 'Differences only', display: 'Show in details',
    inherit: 'Notify separately', defer: 'Wait for summary', same: 'Choose two independent runs.', stale: 'The task or version changed. Refresh and try again.',
    unavailable: 'No verified run', loading: 'Working…', trial: 'Preview', cancel: 'Exit preview', save: 'Save for all similar tasks',
    saved: 'Change saved.', undo: 'Undo last change', disable: 'Disable', enable: 'Enable', active: 'Enabled', inactive: 'Disabled',
    explain: 'Show rule', collapse: 'Hide rule', installed: 'Current version', noVersion: 'Not installed', preview: 'Preview',
    empty: 'No verified phone tasks in this list.', bind: 'Use on these two', created: 'Group created.', groups: 'My groups',
    scope: 'Saving updates the task action. Apply it to two selected runs to create a group.', scopeOne: 'All compatible task details will use this view.',
    why: 'Compare complete results after both tasks end. Requests for your input and failures keep their usual alerts.', tryInfo: 'Preview does not run the action.',
    previewOff: 'Original tasks and results are retained.', chooseAgain: 'The task scope changed. Select the runs again.', report: 'Commit unconfirmed. Refresh to check.',
    unchanged: 'Already current', unknown: 'Unavailable', reason: 'Could not complete', compareMissing: 'Group creation is unavailable on this device.',
  },
};

function ruleText(definition: TaskDefinition | undefined, language: Language) {
  const t = labels[language];
  if (!definition) return t.noVersion;
  const show = definition.steps.at(-1)?.show;
  if (definition.targets.arity === 1) return show === 'elapsed' || show === 'compact' || show === 'progress' ? t[show] : t.unknown;
  return [show === 'all' ? t.all : t.differences, definition.notify?.memberDone === 'defer' ? t.defer : t.inherit, t.why].join(' · ');
}

function problemText(error: unknown, language: Language) {
  const t = labels[language], code = error instanceof Error ? error.message : 'UNAVAILABLE';
  if (code === 'SAME_RUN') return t.same;
  if (['PLAN_STALE', 'STALE_TARGET', 'REV_CONFLICT'].includes(code)) return t.stale;
  if (code === 'NOT_CONFIRMED') return t.report;
  if (['LIVE_CAP_NOT_READY', 'UNSUPPORTED_OPERATION', 'UNKNOWN_METHOD'].includes(code)) return t.upgrade;
  return /^[A-Z_]{1,50}$/.test(code) ? t.reason + ' · ' + code : t.reason;
}

/** Scoped, declarative edits. A preview never invokes a task or writes a capability root. */
export function LiveEditSheet({tasks, initialTask, activeThreadId, language, onClose, onGroups, onGroupCreated}: LiveEditSheetProps) {
  const t = labels[language], zh = language === 'zh';
  const [data, setData] = useState<Data | null>(null);
  const [choices, setChoices] = useState<EditOptions>(initialOptions);
  const [selected, setSelected] = useState<string[] | null>(null);
  const [plan, setPlan] = useState<Plan | null>(null);
  const [problem, setProblem] = useState('');
  const [message, setMessage] = useState('');
  const [explain, setExplain] = useState(false);
  const [busy, setBusy] = useState(true);
  const [created, setCreated] = useState<string | null>(null);
  const [life] = useState(() => {
    let active = false, running = false;
    return {
      mount: () => { active = true; return () => { active = false; }; },
      active: () => active,
      enter() { if (running || !active) return false; running = true; return true; },
      leave() { running = false; },
    };
  });
  const status = data?.registry;
  const pair = choices.kind === 'compare';
  const capId = editCapId(choices.kind);
  const current = status?.active[capId];
  const rows = scopedRuns(data?.items ?? [], tasks, activeThreadId);
  const pick = selected ?? initialSelection(rows, initialTask);
  const chosen = pick.map(id => rows.find(r => r.objectRef === id)).filter((row): row is LiveRun => !!row);
  const selectedValid = chosen.length === pick.length;
  const samples = pair ? chosen : (chosen.length ? chosen : rows).slice(0, 1);
  const [previewTime, setPreviewTime] = useState(0);
  const applied = status ? displaySettings(status, choices.kind) : null;
  const unchanged = current?.enabled && applied && (pair
    ? choices.show === applied.show && choices.defer === applied.defer
    : choices.display === applied.display);

  useEffect(() => life.mount(), [life]);
  const onRemoteChange = useEffectEvent((previous: Registry, registry: Registry) => {
    if (busy || status?.rootRev !== previous.rootRev) return;
    const {updated, conflict} = reconcileEditor(previous, registry, choices);
    setData(old => old ? {...old, registry} : old);
    setChoices(updated);
    setPlan(null);
    setProblem(conflict || plan ? t.stale : '');
    setMessage('');
  });
  // The agent may edit this type while the sheet is open. A preview on the old root
  // cannot be applied. Preserve unsaved choices and show the current authoritative state.
  useEffect(() => {
    if (busy || !status) return;
    let mounted = true;
    let unsubscribe: (() => void) | undefined;
    let seq = 0;
    const refreshRegistry = async () => {
      const ticket = ++seq;
      try {
        const registry = await client<Registry>('status');
        if (!mounted || ticket !== seq || registry.rootRev === status.rootRev) return;
        onRemoteChange(status, registry);
      } catch {
        if (mounted && ticket === seq) { setPlan(null); setProblem(t.unavailable); }
      }
    };
    void import('../native/liveCapability').then(({watchLiveCapabilities}) => {
      if (mounted) {
        unsubscribe = watchLiveCapabilities(refreshRegistry);
        void refreshRegistry();
      }
    }).catch(() => { /* A pre-N2 APK still supports manual refresh. */ });
    return () => { mounted = false; unsubscribe?.(); };
  }, [busy, status, t]);
  useEffect(() => {
    let active = true;
    fetchData().then(next => {
      if (!active) return;
      setData(next);
      setChoices(displaySettings(next.registry, 'detail'));
    }).catch(error => { if (active) setProblem(problemText(error, language)); })
      .finally(() => { if (active) setBusy(false); });
    return () => { active = false; };
  }, [language]);

  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      if (!busy) {
        if (plan) setPlan(null); else onClose();
      }
      return true;
    });
    return () => sub.remove();
  }, [busy, plan, onClose]);

  function update(change: Partial<EditOptions>) {
    if (busy) return;
    setChoices(prev => ({...prev, ...change}));
    setPlan(null); setProblem(''); setMessage(''); setExplain(false); setCreated(null);
  }
  function perform(action: () => Promise<void>) {
    if (busy || !life.enter()) return;
    setBusy(true); setProblem(''); setMessage('');
    action().catch(error => {
      if (!life.active()) return;
      setProblem(problemText(error, language)); setPlan(null);
    }).finally(() => {
      life.leave();
      if (life.active()) setBusy(false);
    });
  }
  async function refresh() {
    const next = await fetchData();
    if (!life.active()) return;
    const sameRuns = chosen.filter(item => next.items.some(other => other.objectRef === item.objectRef && other.runRef === item.runRef));
    setData(next); setPlan(null); setSelected(sameRuns.map(item => item.objectRef));
    if (sameRuns.length !== chosen.length) setProblem(t.chooseAgain);
    setChoices(displaySettings(next.registry, choices.kind));
  }
  function mutate(op: 'apply' | 'undo' | 'enable' | 'disable' | 'invoke') {
    perform(async () => {
      if (!status) return;
      const expectedRootRev = status.rootRev;
      let args: Record<string, unknown> = {expectedRootRev, capId};
      if (op === 'apply') {
        if (!plan || plan.expectedRootRev !== expectedRootRev || plan.expiresAtMs <= Date.now()) throw new Error('PLAN_STALE');
        args = {planId: plan.planId, planDigest: plan.planDigest, expectedRootRev};
      } else if (op === 'invoke') {
        if (!current?.enabled || !unchanged || created) throw new Error('STALE_TARGET');
        args.revId = current.revId;
        args.targets = bindPair(rows, pick);
      }
      const answer = await writeEdit(client, op, args, await requestId());
      if (!life.active()) return;
      setPlan(null);
      if (op === 'invoke') {
        const id = answer.detail?.groupId;
        if (!id) throw new Error('NOT_CONFIRMED');
        setCreated(id); setMessage(t.created);
        if (onGroupCreated) { onGroupCreated(id); return; }
      } else setMessage(t.saved);
      await refresh();
    });
  }
  function trial() {
    perform(async () => {
      if (!status) return;
      const preview = await prepareEdit(client, choices, status.rootRev, await requestId());
      if (life.active()) { setPreviewTime(Date.now()); setPlan(preview); }
    });
  }
  const button = (key: string, text: string, onPress: () => void, primary = false, disabled = false, selected?: boolean) =>
    <Pressable testID={'live-edit-' + key} key={key} accessibilityRole="button" accessibilityLabel={text}
      accessibilityState={{disabled: busy || disabled, selected}} disabled={busy || disabled} onPress={onPress}
      style={({pressed}) => [styles.button, primary && styles.primaryButton, pressed && styles.pressed, (busy || disabled) && styles.disabled]}>
      <Text style={[chatType.bodyMdMedium(zh), primary ? styles.primaryInk : styles.ink, styles.center]}>{text}</Text>
    </Pressable>;
  const label = (text: string) => <Text style={[chatType.bodySmMedium(zh), styles.muted]}>{text}</Text>;
  const line = (text: string) => <Text style={[chatType.bodyMd(zh), styles.ink]}>{text}</Text>;
  return <View style={StyleSheet.absoluteFill} accessibilityViewIsModal testID="live-edit">
    <Pressable accessibilityRole="button" accessibilityLabel={t.close} disabled={busy} style={[StyleSheet.absoluteFill, styles.scrim]} onPress={onClose}/>
    <View style={styles.sheet}>
      <View style={styles.head}>
        <Text accessibilityRole="header" style={[chatType.bodyLgMedium(zh), styles.ink, styles.grow]}>{t.title}</Text>
        {onGroups && <Pressable accessibilityRole="button" testID="live-edit-groups" onPress={onGroups} disabled={busy} style={styles.link}>
          <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>{t.groups}</Text>
        </Pressable>}
        <RoundButton icon="close" iconSize={16} size={40} label={t.close} testID="live-edit-close" onPress={() => { if (!busy) onClose(); }}/>
      </View>
      <ScrollView keyboardShouldPersistTaps="handled" style={styles.scroller} contentContainerStyle={styles.body}>
        {data && <>
          <View style={styles.row}>{(['detail', 'compare'] as const).map(kind =>
            button(kind, t[kind], () => update({kind}), choices.kind === kind, false, choices.kind === kind))}</View>
          {pair ? <>
            {label(t.result)}
            <View style={styles.row}>{(['differences', 'all'] as const).map(show =>
              button(show, t[show], () => update({show}), choices.show === show, false, choices.show === show))}</View>
            {label(t.policy)}
            <View style={styles.row}>{([false, true] as const).map(defer =>
              button(defer ? 'defer' : 'inherit', defer ? t.defer : t.inherit, () => update({defer}), defer === choices.defer, false, defer === choices.defer))}</View>
            {label(t.scope)}
          </> : <>
            {label(t.display)}
            <View style={styles.row}>{(['elapsed', 'progress', 'compact'] as const).map(display =>
              button(display, t[display], () => update({display}), choices.display === display, false, choices.display === display))}</View>
            {label(t.scopeOne)}
          </>}
          <View style={styles.panel}>
            {label(current ? t.installed + ' · ' + (current.enabled ? t.active : t.inactive) : t.noVersion)}
            {current && line(ruleText(current.definition, language))}
            {plan && <>
              <View style={styles.divider}/>
              {label(t.preview)}
              {line(ruleText(plan.definition, language))}
              {samples.map(row => <View key={row.objectRef}>
                <Text style={[chatType.bodyMdMedium(zh), styles.ink]} numberOfLines={2}>{row.title || row.brokerTaskId}</Text>
                {label(pair || choices.display === 'compact' ? statusWord(row.state === 'needs' ? 'needsYou' : row.state, language)
                  : previewField(row, choices.display, previewTime) ?? t.unknown)}
              </View>)}
              {label(t.tryInfo)}
            </>}
          </View>
          {plan ? <View style={styles.row}>
            {button('cancel', t.cancel, () => setPlan(null))}
            {button('save', t.save, () => mutate('apply'), true)}
          </View> : button('preview', unchanged ? t.unchanged : t.trial, trial, !unchanged, !!unchanged)}
          {current && <View style={styles.row}>
            {button('explain', explain ? t.collapse : t.explain, () => setExplain(!explain))}
            {button('enable', current.enabled ? t.disable : t.enable, () => mutate(current.enabled ? 'disable' : 'enable'))}
            {button('undo', t.undo, () => mutate('undo'))}
          </View>}
          {explain && current && <View style={styles.panel}>
            {label(t.installed + ' · ' + current.revId.slice(0, 10))}
            {line(current.definition.steps.map(step => {
              if (step.kind === 'allTerminal') return zh ? '等待两项结束' : 'Wait for both';
              if (step.kind === 'compareClaims') return zh ? '核对原文' : 'Compare sources';
              return zh ? '显示结果' : 'Show result';
            }).join(' → '))}
            {label(t.previewOff)}
          </View>}
          {pair && <>
            <View style={styles.divider}/>
            {label(t.choose + '  ' + chosen.length + ' / 2')}
            {rows.length === 0 && line(t.empty)}
            {rows.map(row => {
              const checked = pick.includes(row.objectRef);
              const disabled = !row.runRef || (!checked && chosen.length >= 2);
              const state = statusWord(row.state === 'needs' ? 'needsYou' : row.state, language);
              return <Pressable key={row.objectRef} testID={'live-edit-run-' + row.objectRef} accessibilityRole="checkbox"
                accessibilityState={{checked, disabled: disabled || busy}} disabled={disabled || busy}
                onPress={() => {setSelected(changeSelection(chosen.map(value => value.objectRef), row)); setCreated(null); setMessage('');}}
                style={({pressed}) => [styles.task, checked && styles.chosen, pressed && styles.pressed]}>
                <View style={styles.grow}>
                  <Text style={[chatType.bodyMdMedium(zh), styles.ink]} numberOfLines={2}>{row.title || row.brokerTaskId}</Text>
                  {label([state, '#' + row.brokerTaskId, row.runRef ? '' : t.unavailable].filter(Boolean).join(' · '))}
                </View>
                <Text style={[chatType.bodyLgMedium(), styles.ink]}>{checked ? '✓' : '○'}</Text>
              </Pressable>;
            })}
            {!selectedValid && line(t.chooseAgain)}
            {!data.available.has('invoke') && line(t.compareMissing)}
            {created ? line(t.created) : button('invoke', t.bind, () => mutate('invoke'), true,
              !unchanged || chosen.length !== 2 || !selectedValid || !!plan || !data.available.has('invoke'))}
          </>}
        </>}
        {(busy || problem || message) ? <Text accessibilityLiveRegion="polite"
          style={[chatType.bodyMd(zh), problem ? styles.error : styles.muted]}>{busy ? (data ? t.loading : t.refreshing) : problem || message}</Text> : null}
        {!busy && button('refresh', t.retry, () => perform(refresh))}
      </ScrollView>
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  scrim: {backgroundColor: chatColors.scrim},
  sheet: {position: 'absolute', left: 0, right: 0, bottom: 0, maxHeight: '90%', borderTopLeftRadius: 24,
    borderTopRightRadius: 24, backgroundColor: chatColors.popover, overflow: 'hidden'},
  head: {flexDirection: 'row', alignItems: 'center', gap: 10, paddingHorizontal: chatMetrics.side, paddingVertical: 8,
    borderBottomWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  link: {minHeight: 44, justifyContent: 'center'},
  scroller: {flexShrink: 1},
  body: {paddingHorizontal: chatMetrics.side, paddingTop: 14, paddingBottom: 64, gap: 12},
  row: {flexDirection: 'row', alignItems: 'center', flexWrap: 'wrap', gap: 8},
  divider: {height: StyleSheet.hairlineWidth, backgroundColor: chatColors.hairline},
  panel: {padding: 14, borderRadius: 16, backgroundColor: chatColors.surfaceRaised, gap: 7},
  task: {flexDirection: 'row', alignItems: 'center', padding: 12, gap: 12, borderRadius: 14, borderWidth: 1, borderColor: chatColors.hairline},
  chosen: {backgroundColor: chatColors.fillControl, borderColor: chatColors.textSecondary},
  button: {minHeight: 44, paddingHorizontal: 13, paddingVertical: 10, flexGrow: 1, flexShrink: 1,
    borderRadius: 14, backgroundColor: chatColors.fillControl, alignItems: 'center', justifyContent: 'center'},
  primaryButton: {backgroundColor: chatColors.pill},
  primaryInk: {color: chatColors.pillText},
  ink: {color: chatColors.textPrimary},
  muted: {color: chatColors.textTertiary},
  error: {color: chatColors.statusFailed},
  grow: {flex: 1, minWidth: 0},
  center: {textAlign: 'center'},
  pressed: {opacity: 0.7},
  disabled: {opacity: 0.56},
}));
