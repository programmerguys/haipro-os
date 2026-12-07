/** The sidebar's view of the computers' delegated runs (hooks/remoteTaskFeed), read only while [active]. */
import {useEffect, useSyncExternalStore} from 'react';
import {AppState} from 'react-native';
import {callAgent} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {RemoteTaskFeed, type RemoteTaskSnapshot} from './remoteTaskFeed';

let shared: RemoteTaskFeed | null = null;
function feed(): RemoteTaskFeed {
  return shared ??= new RemoteTaskFeed(args => AppState.currentState === 'active'
    ? retryWhileBusy(() => callAgent('delegates', {operation: 'list', args}))
    : Promise.reject(new Error('BACKGROUND')));
}

export function useRemoteTasks(active: boolean): RemoteTaskSnapshot {
  const source = feed();
  useEffect(() => active ? source.start() : undefined, [active, source]);
  return useSyncExternalStore(source.subscribe, source.snapshot);
}
