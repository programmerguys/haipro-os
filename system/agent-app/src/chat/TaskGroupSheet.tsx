import React, {useEffect, useRef, useState} from 'react';
import {AppState, BackHandler, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {newRequestId} from '../native/agent';
import {liveCap, watchLiveCapabilities} from '../native/liveCapability';
import type {StripTask} from '../model/projects';
import {RoundButton} from './ChatOverlays';
import {chatColors, chatMetrics, chatType, themedStyles} from './chatTheme';
import {statusWord} from './TopTaskStrip';
import {evidenceValue, groupEvidence, groupInScope, readSourcePage, readGroups, reviseGroup, visibleThreads,
  type Group, type GroupChange, type GroupDetail, type Member, type SourcePage, type SourceTarget} from './taskGroupModel';

type Props = {
  tasks: readonly StripTask[];
  activeThreadId?: string;
  initialId?: string;
  language: 'zh' | 'en';
  onClose: () => void;
  onOpenTask?: (task: StripTask) => void;
};

const labels = {
  zh: {
    title: '我的组合', close: '关闭', back: '返回', details: '组合详情', empty: '当前会话还没有组合。可在「修改这里」中选择两个独立任务。',
    waiting: '等待两项结束', finished: '已完成', partial: '结果不完整', stopped: '已停止汇总',
    equal: '比较项一致', different: '发现差异', inconclusive: '暂时无法判断', unavailable: '来源不可用',
    retry: '重新核对结果', stop: '仅停止汇总', stopInfo: '停止汇总不会中断原任务。', undo: '撤销本组修改',
    differences: '只看差异', all: '全部结论', rule: '只修改这一组', deferred: '普通完成提醒等待汇总', inherit: '保留各自的完成提醒',
    loading: '读取中…', refresh: '刷新', err: '暂时无法读取组合', conflict: '组合版本已有变化，请刷新后重试。',
    noEvidence: '当前没有可核查的对照项。', pending: '等待桌面确认，本次可能仍有单项提醒', updated: '本组已更新', source: '本轮原文', collapse: '收起原文', previous: '上一页', next: '下一页', changed: '原文版本已改变，请重新核对来源。',
    noUndo: '没有可撤销的修改', outside: '该组合已不可用或不在当前会话范围内。', verify: '暂未确认结果，请刷新查看。',
  },
  en: {
    title: 'My groups', close: 'Close', back: 'Back', details: 'Group details', empty: 'No groups in this conversation yet. Choose two independent runs in Edit here.',
    waiting: 'Waiting for both', finished: 'Finished', partial: 'Incomplete results', stopped: 'Summary stopped',
    equal: 'Compared items agree', different: 'Differences found', inconclusive: 'Inconclusive', unavailable: 'Source unavailable',
    retry: 'Check results again', stop: 'Stop summary only', stopInfo: 'The original tasks keep running.', undo: 'Undo group change',
    differences: 'Differences only', all: 'All findings', rule: 'Change this group only', deferred: 'Wait for a combined completion alert', inherit: 'Keep separate completion alerts',
    loading: 'Reading…', refresh: 'Refresh', err: 'Could not load groups', conflict: 'Group changed. Refresh and try again.',
    noEvidence: 'No verifiable items in this view.', pending: 'Home has not confirmed yet. Separate alerts may still appear.', updated: 'Group updated', source: 'Original reply', collapse: 'Hide reply', previous: 'Previous', next: 'Next', changed: 'Source changed. Check this run again.',
    noUndo: 'Nothing to undo', outside: 'Group unavailable in this conversation.', verify: 'Result unconfirmed. Refresh to check.',
  },
};

type Copy = typeof labels.zh;
function problem(error: unknown, t: Copy) {
  const code = error instanceof Error ? error.message : '';
  if (code === 'STALE_TARGET' || code === 'GROUP_NOT_FOUND') return t.outside;
  if (['REV_CONFLICT', 'PLAN_STALE', 'STALE_GENERATION'].includes(code)) return t.conflict;
  if (code === 'NOT_CONFIRMED') return t.verify;
  if (code === 'SOURCE_CHANGED') return t.changed;
  if (['SOURCE_UNAVAILABLE', 'SOURCE_EXPIRED', 'RESULT_INCOMPLETE'].includes(code)) return t.unavailable;
  if (code === 'NOTHING_TO_UNDO' || code === 'HISTORY_EMPTY') return t.noUndo;
  return /^[A-Z_]{1,64}$/.test(code) ? t.err + ' · ' + code : t.err;
}

const titleFor = (member: Member) => member.title?.trim() || '#' + member.brokerTaskId;
type Snapshot = {groups: Group[]; detail: GroupDetail | null; target?: string; scope: string};

/** Changing a deep link starts a fresh scope; neither page text nor in-flight reads cross this boundary. */
export function TaskGroupSheet(props: Props) {
  return <ScopedGroups key={props.initialId || 'index'} {...props}/>;
}

function ScopedGroups({tasks, activeThreadId, initialId, language, onClose}: Props) {
  const t = labels[language], zh = language === 'zh';
  const [target, setTarget] = useState(initialId);
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [refreshKey, reload] = useState(0);
  const [busy, setBusy] = useState(false);
  const writing = useRef(false);
  const threads = visibleThreads(tasks, activeThreadId);
  const scope = JSON.stringify([...threads].sort());
  const current = snapshot?.target === target && snapshot?.scope === scope ? snapshot : null;
  const detail = current?.detail && groupInScope(current.detail.group, threads) ? current.detail : null;
  const group = detail?.group;
  const findings = group ? groupEvidence(group) : [];

  useEffect(() => {
    let mounted = true, reading = false, queued = false;
    const visible = new Set<string>(JSON.parse(scope));
    const refresh = async () => {
      if (!mounted || writing.current || AppState.currentState === 'background') return;
      if (reading) { queued = true; return; }
      reading = true;
      try {
        const data = await readGroups(liveCap, visible, target);
        if (mounted && !writing.current) {
          setSnapshot({...data, target, scope});
          setError('');
        }
      } catch (e) {
        if (mounted && !writing.current) { setError(problem(e, t)); setSnapshot(null); }
      } finally {
        reading = false;
        if (mounted && queued) { queued = false; void refresh(); }
      }
    };
    const release = watchLiveCapabilities(refresh);
    const active = AppState.addEventListener('change', state => { if (state === 'active') void refresh(); });
    const fallback = setInterval(refresh, 2000);
    void refresh();
    return () => {
      mounted = false;
      active.remove(); release(); clearInterval(fallback);
    };
  }, [scope, target, refreshKey, t]);

  function open(id?: string) {
    if (writing.current) return;
    setNotice(''); setError(''); setTarget(id);
  }
  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      if (!writing.current) {
        if (target) open(); else onClose();
      }
      return true;
    });
    return () => sub.remove();
  }, [target, onClose]);

  async function change(value: GroupChange) {
    if (!detail || writing.current) return;
    writing.current = true;
    setBusy(true); setNotice('');
    try {
      await reviseGroup(liveCap, newRequestId, detail, value);
      setNotice(t.updated);
    } catch (e) {
      setNotice(problem(e, t));
    } finally {
      writing.current = false;
      setBusy(false); setSnapshot(null); reload(v => v + 1);
    }
  }

  const label = (text: string) => <Text style={[chatType.bodySm(zh), styles.muted]}>{text}</Text>;
  const line = (text: string) => <Text selectable style={[chatType.bodyMd(zh), styles.ink]}>{text}</Text>;
  const action = (op: GroupChange, selected = false) => <Pressable
    testID={'live-group-' + op} accessibilityRole="button" accessibilityLabel={t[op]}
    disabled={busy || selected} accessibilityState={{selected, disabled: busy || selected}}
    onPress={() => { void change(op); }}
    style={({pressed}) => [styles.button, selected && styles.selected, pressed && styles.pressed]}>
    <Text style={[chatType.bodyMdMedium(zh), selected ? styles.inverse : styles.ink]}>{t[op]}</Text>
  </Pressable>;
  return <View style={StyleSheet.absoluteFill} accessibilityViewIsModal testID="live-groups">
    <Pressable accessibilityRole="button" accessibilityLabel={t.close} disabled={busy} onPress={onClose}
      style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <View style={styles.sheet}>
      <View style={styles.head}>
        {target && <Pressable testID="live-group-back" accessibilityRole="button" accessibilityLabel={t.back} disabled={busy}
          style={styles.link} onPress={() => open()}>
          <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>‹ {t.back}</Text>
        </Pressable>}
        <Text accessibilityRole="header" style={[chatType.bodyLgMedium(zh), styles.ink, styles.grow]}>{target ? t.details : t.title}</Text>
        <RoundButton icon="close" iconSize={16} size={40} label={t.close} testID="live-groups-close" onPress={() => { if (!busy) onClose(); }}/>
      </View>
      <ScrollView key={target || 'index'} style={styles.scroll} contentContainerStyle={styles.content}>
        {(notice || error || !current || busy) && <Text accessibilityLiveRegion="polite"
          style={[chatType.bodyMd(zh), error ? styles.error : styles.muted]}>{error || (busy ? t.loading : notice || t.loading)}</Text>}
        {error && <Pressable accessibilityRole="button" style={styles.button} onPress={() => reload(v => v + 1)}>
          <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>{t.refresh}</Text>
        </Pressable>}
        {current && !target && current.groups.length === 0 && line(t.empty)}
        {current && !target && current.groups.map(item =>
          <Pressable key={item.groupId} testID={'live-group-open-' + item.groupId} accessibilityRole="button"
            onPress={() => open(item.groupId)} style={({pressed}) => [styles.card, pressed && styles.pressed]}>
            {label(t[item.phase] + ' · ' + new Date(item.createdAtMs).toLocaleString(zh ? 'zh-CN' : 'en-US'))}
            <Text numberOfLines={3} style={[chatType.bodyLgMedium(zh), styles.ink]}>{item.members.map(titleFor).join('  ×  ')}</Text>
            {item.decision && label(t[item.decision])}
          </Pressable>)}
        {group && <>
          <View style={styles.card}>
            {label(t[group.phase] + ' · v' + group.generation)}
            {group.decision && <Text style={[chatType.bodyLgMedium(zh), styles.ink]}>{t[group.decision]}</Text>}
            {group.basis === 'exact_text' && line(zh ? '只核对了字面内容，未判断语义。' : 'Compared the exact text only. Meaning was not inferred.')}
            {!!group.reason && label(group.reason)}
            {group.phase === 'waiting' && label(group.deferDone ? (detail?.acknowledged ? t.deferred : t.pending) : t.inherit)}
            {group.phase === 'waiting' && label((zh ? '等待至 ' : 'Waiting until ') + new Date(group.expiresAtMs).toLocaleTimeString(zh ? 'zh-CN' : 'en-US'))}
          </View>
          {group.members.map((member, i) => {
            const state = member.state === 'unavailable' ? t.unavailable : statusWord(member.state === 'needs' ? 'needsYou' : member.state, language);
            const digest = i === 0 ? group.leftDigest : group.rightDigest;
            const identity = JSON.stringify([scope, group.groupId, group.generation, i, member.runRef, digest]);
            return <View key={identity} style={styles.member}>
              {label((i ? 'B' : 'A') + ' · ' + state + ' · #' + member.brokerTaskId)}
              {line(titleFor(member))}
              {member.state === 'done' && !!member.runRef && !!digest && <SourceReader language={language}
                name={titleFor(member)} groupId={group.groupId} member={i} runRef={member.runRef} digest={digest}/>}
            </View>;
          })}
          {!group.detached && group.phase !== 'stopped' && <>
            {label(t.rule)}
            <View style={styles.row}>{action('differences', group.show === 'differences')}{action('all', group.show === 'all')}{group.previousShow && action('undo')}</View>
          </>}
          {findings.map((item, i) => <View key={item.key + i} style={styles.card}>
            <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>{item.key}</Text>
            {line('A   ' + evidenceValue(item.left))}
            {line('B   ' + evidenceValue(item.right))}
          </View>)}
          {!findings.length && group.phase === 'finished' && group.decision !== 'equal' && label(t.noEvidence)}
          {!group.detached && group.phase === 'partial' && action('retry')}
          {group.phase === 'waiting' && <>{action('stop')}{label(t.stopInfo)}</>}
        </>}
      </ScrollView>
    </View>
  </View>;
}

/** Keep a single page in memory and only numeric cursors for older pages. Reauthorize on every turn. */
function SourceReader({language, name, groupId, member, runRef, digest}: SourceTarget & {language: Props['language']; name: string}) {
  const t = labels[language], zh = language === 'zh';
  const [cursor, setCursor] = useState<{offsets: number[]} | null>(null);
  const [result, setResult] = useState<{page?: SourcePage; error?: string}>({});
  const opened = cursor !== null;
  const open = (next: typeof cursor) => { setResult({}); setCursor(next); };
  useEffect(() => {
    if (!cursor) return;
    let current = true;
    const offset = cursor.offsets.at(-1) ?? 0;
    readSourcePage(liveCap, {groupId, member, runRef, digest}, offset)
      .then(page => { if (current) setResult({page}); })
      .catch(error => { if (current) setResult({error: problem(error, t)}); });
    const sub = AppState.addEventListener('change', phase => {
      if (phase !== 'active') { current = false; setResult({}); setCursor(null); }
    });
    return () => { current = false; sub.remove(); };
  }, [cursor, groupId, member, runRef, digest, t]);

  const page = result.page;
  return <View>
    <Pressable accessibilityRole="button" testID={'live-group-source-' + member} accessibilityState={{expanded: opened}}
      accessibilityLabel={(opened ? t.collapse : t.source) + ' ' + name} style={styles.link}
      onPress={() => open(opened ? null : {offsets: [0]})}>
      <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>{opened ? t.collapse : t.source} {opened ? '⌃' : '⌄'}</Text>
    </Pressable>
    {cursor && <View style={styles.card}>
      {!page ? <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(zh), result.error ? styles.error : styles.muted]}>
        {result.error || t.loading}
      </Text> : <>
        <View style={styles.row}>
          {cursor.offsets.length > 1 && <Pressable style={styles.button} accessibilityRole="button" testID={'live-group-prev-' + member}
            onPress={() => open({offsets: cursor.offsets.slice(0, -1)})}>
            <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>{t.previous}</Text>
          </Pressable>}
          {page.nextOffset !== null && <Pressable style={styles.button} accessibilityRole="button" testID={'live-group-next-' + member}
            onPress={() => { if (page.nextOffset !== null) open({offsets: [...cursor.offsets, page.nextOffset]}); }}>
            <Text style={[chatType.bodyMdMedium(zh), styles.ink]}>{t.next}</Text>
          </Pressable>}
        </View>
        <Text testID={'live-group-source-text-' + member} selectable style={[chatType.bodyMd(zh), styles.ink]}>{page.text}</Text>
      </>}
    </View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  scrim: {backgroundColor: chatColors.scrim},
  sheet: {position: 'absolute', left: 0, right: 0, bottom: 0, maxHeight: '90%', borderTopLeftRadius: 24,
    borderTopRightRadius: 24, backgroundColor: chatColors.popover, overflow: 'hidden'},
  scroll: {flexShrink: 1},
  head: {flexDirection: 'row', alignItems: 'center', gap: 12, paddingHorizontal: chatMetrics.side, paddingVertical: 9,
    borderBottomWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  content: {paddingHorizontal: chatMetrics.side, paddingTop: 16, paddingBottom: 64, gap: 13},
  row: {flexDirection: 'row', flexWrap: 'wrap', gap: 8},
  member: {gap: 5, borderBottomWidth: StyleSheet.hairlineWidth,
    borderColor: chatColors.hairline, paddingBottom: 12},
  card: {padding: 15, backgroundColor: chatColors.surfaceRaised, borderRadius: 16, gap: 8},
  button: {minHeight: 44, paddingHorizontal: 13, paddingVertical: 10, borderRadius: 14, backgroundColor: chatColors.fillControl,
    flexShrink: 1, flexGrow: 1, alignItems: 'center', justifyContent: 'center'},
  selected: {backgroundColor: chatColors.pill},
  inverse: {color: chatColors.pillText},
  link: {minHeight: 44, justifyContent: 'center'},
  ink: {color: chatColors.textPrimary},
  muted: {color: chatColors.textTertiary},
  error: {color: chatColors.statusFailed},
  grow: {flex: 1, minWidth: 0},
  pressed: {opacity: 0.7},
}));
