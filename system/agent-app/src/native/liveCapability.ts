import {callAgent, onLiveCapChanged} from './agent';

type Reply = {ok: boolean; code?: string};
const changed = new Set<() => void>();
const writes = new Set(['apply', 'disable', 'enable', 'undo', 'invoke', 'group/retry', 'group/stop']);

export function watchLiveCapabilities(refresh: () => void) {
  changed.add(refresh);
  const observer = onLiveCapChanged(refresh);
  return () => {changed.delete(refresh); observer?.remove();};
}

/** No synthetic fallback. A mutation retry must reuse the original request id and expected root. */
export async function liveCap<T = Record<string, unknown>>(operation: string, args: Record<string, unknown> = {}): Promise<T> {
  const response = await callAgent<T & Reply>('livecap', {operation, args});
  if (response?.ok !== true) throw new Error(response?.code ?? 'INVALID_RESPONSE');
  if (writes.has(operation)) {
    for (const refresh of changed) {
      try { refresh(); } catch { /* Updating a view cannot change an accepted operation. */ }
    }
  }
  return response;
}
