/** The open Task run sheet's record (hooks/taskRunFeed) on the device gateway. */
import {useEffect, useMemo, useSyncExternalStore} from 'react';
import {callAgent, newRequestId} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {sessionClient} from './useExternalSessions';
import {TaskRunFeed, type TaskRunCalls, type TaskRunSnapshot} from './taskRunFeed';
import type {StripTask} from '../model/projects';
import {taskTraceTextFor} from '../i18n/taskTrace';
import {textFor, type Language, type TextKey} from '../i18n';

const calls: TaskRunCalls = {
  delegates: (operation, args) => retryWhileBusy(() => callAgent('delegates', {operation, args})),
  readSession: threadId => callAgent('readSession', {threadId}),
  steerThread: (threadId, text, expectedTurnId) => expectedTurnId
    ? callAgent('steer', {threadId, text, expectedTurnId, requestId: newRequestId()})
    : callAgent('sendMessage', {threadId, text, requestId: newRequestId()}),
  interruptThread: (threadId, turnId) => callAgent('interrupt', {threadId, turnId}),
  readTranscript: session => sessionClient().read(session),
};

const idle: TaskRunSnapshot = {view: {prompt: '', blocks: []}, status: 'done', loading: false, failed: false, waiting: false, canSteer: false};
const noFeed = {subscribe: () => () => {}, snapshot: () => idle};

/** One feed per opened Task; null closes it. */
export function useTaskRun(task: StripTask | null, language: Language): {snapshot: TaskRunSnapshot; feed: TaskRunFeed | null} {
  const key = task ? `${task.origin}:${task.id}` : '';
  // The feed follows the opened Task, not each new capsule object for it.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const feed = useMemo(() => task ? new TaskRunFeed(task, calls, {t: taskTraceTextFor(language), translate: name => textFor(language)(name as TextKey)}) : null, [key, language]);
  useEffect(() => feed?.start(), [feed]);
  const source = feed ?? noFeed;
  const snapshot = useSyncExternalStore(source.subscribe, source.snapshot);
  return {snapshot, feed};
}
