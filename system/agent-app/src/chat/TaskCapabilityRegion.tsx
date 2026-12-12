import React, {useEffect, useMemo, useState} from 'react';
import {AppState, Text} from 'react-native';
import type {StripTask} from '../model/projects';
import {GenUiSurface} from '../genui/GenUiSurface';
import {liveCap, watchLiveCapabilities} from '../native/liveCapability';
import {regionTree, selectorFor, type Projection, type RunTarget} from './taskRegionModel';
import {useSafeRegion} from './useSafeRegion';
import {chatColors, chatType} from './chatTheme';

type Entry = {enabled: boolean; revId: string; definition: {targets: {type: string; arity: number}; steps: {show?: string}[]}};
type Frame = {model: Projection; stamp: number; now: number};
let epoch = 0;

/** Only one visible region in a run sheet. A changed definition never replaces the editor or its parents. */
export function TaskCapabilityRegion({task, language}: {task: StripTask; language: 'zh' | 'en'}) {
  const [mount] = useState(() => ++epoch);
  const [stamp] = useState(() => { let revision = 0; return () => ++revision; });
  const [sample, setSample] = useState<Frame | null>(null);
  const [notice, setNotice] = useState('');
  const zh = language === 'zh';
  const {origin, taskId, threadId} = task;
  useEffect(() => {
    const selector = selectorFor({origin, taskId, threadId});
    if (!selector) return;
    let closed = false, request = 0;
    let current: Projection | undefined;
    const refresh = async () => {
      const token = ++request;
      let hasDefinition = false;
      try {
        const registry = await liveCap<{active: Record<string, Entry>}>('snapshot');
        if (closed || token !== request) return;
        const rows = Object.entries(registry.active).filter(([, e]) => e.enabled && e.definition.targets.type === 'task' && e.definition.targets.arity === 1);
        const row = rows.find(([id]) => id === 'task.detail') ?? rows[0];
        if (row) {
          hasDefinition = true;
          const [capId, {revId, definition}] = row;
          const show = definition.steps.at(-1)?.show;
          if (show !== 'elapsed' && show !== 'progress' && show !== 'compact') throw new Error('UNSUPPORTED_PROJECTION');
          const object = await liveCap<RunTarget>('resolve', {type: 'task', selector});
          if (closed || token !== request) return;
          current = {capId, revId, show, object};
          setSample({model: current, stamp: stamp(), now: Date.now()});
        } else { current = undefined; setSample(null); }
        setNotice('');
      } catch (e) {
        if (closed || token !== request) return;
        current = undefined;
        setSample(null);
        setNotice(hasDefinition ? (e instanceof Error ? e.message : 'SOURCE_UNAVAILABLE') : '');
      }
    };
    const release = watchLiveCapabilities(refresh);
    const active = AppState.addEventListener('change', state => { if (state === 'active') void refresh(); });
    const tick = setInterval(() => {
      if (!closed && AppState.currentState === 'active' && current?.show === 'elapsed' &&
          (current.object.state === 'running' || current.object.state === 'needs')) {
        setSample({model: current, stamp: stamp(), now: Date.now()});
      }
    }, 1000);
    const audit = setInterval(() => { if (AppState.currentState === 'active') void refresh(); }, 10_000);
    void refresh();
    return () => { closed = true; clearInterval(tick); clearInterval(audit); release(); active.remove(); };
  }, [origin, taskId, threadId, task.status, task.endedAtMs, stamp, language]);
  const frame = useSafeRegion(sample);
  const tree = useMemo(() => frame ? regionTree(frame.model, frame.now, zh) : null, [frame, zh]);
  const inspect = async ({object, revId, capId}: Projection) => {
    try {
      const target = {objectRef: object.objectRef, ...object.runRef && {runRef: object.runRef}};
      const checked = await liveCap<{task: RunTarget}>('invoke', {capId, revId, targets: [target]});
      setNotice((zh ? '来源 · ' : 'Source · ') + checked.task.source + ' / ' + checked.task.brokerTaskId);
    } catch (e) { setNotice(e instanceof Error ? e.message : 'SOURCE_UNAVAILABLE'); }
  };
  return <>
    {frame && tree && <GenUiSurface surfaceId={'livecap/task/' + mount} tree={tree}
      managed={{mountEpoch: mount, bindingId: frame.model.object.objectRef, renderRev: frame.stamp}}
      style={{width: '100%', height: frame.model.show === 'compact' ? 56 : 106}}
      onReceipt={r => {
        if (r.phase === 'error') setNotice(r.code ?? 'UNSUPPORTED_HOST');
        if (r.phase === 'drawn' || r.phase === 'actionReady') {
          console.info('[LiveOS] target', JSON.stringify({...r, revId: frame.model.revId, presented: null}));
        }
      }}
      onAction={event => { if (event.action === 'task.inspect') void inspect(frame.model); }}/>}
    {!!notice && <Text accessibilityLiveRegion="polite" style={[chatType.bodySm(zh), {color: chatColors.textSecondary}]}>{notice}</Text>}
  </>;
}
