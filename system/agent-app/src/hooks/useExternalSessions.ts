/** Imported conversations (hooks/externalSessions) for the sidebar and the page that opens one; read only while [active]. */
import {useEffect, useSyncExternalStore} from 'react';
import {callAgent} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import {ExternalSessionFeed, externalSessionClient, type ExternalSessionClient, type ExternalSessionSnapshot} from './externalSessions';

let client: ExternalSessionClient | null = null;
let shared: ExternalSessionFeed | null = null;

export function sessionClient(): ExternalSessionClient {
  return client ??= externalSessionClient((operation, args) => retryWhileBusy(() => callAgent('delegates', {operation, args})));
}

export function externalSessionFeed(): ExternalSessionFeed {
  return shared ??= new ExternalSessionFeed(sessionClient());
}

export function useExternalSessions(active: boolean): ExternalSessionSnapshot {
  const source = externalSessionFeed();
  useEffect(() => active ? source.start() : undefined, [active, source]);
  return useSyncExternalStore(source.subscribe, source.snapshot);
}
