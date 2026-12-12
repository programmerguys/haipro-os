import {createGenUiAstBridge, type GenUiAstBridge, type GenUiNative} from './genuiAstPatch.ts';
import {valueEquals, type GenUiTree, type GenUiValue} from './genuiAstProtocol.ts';

export interface GenUiManaged {bindingId: string; mountEpoch: number; renderRev: number}
export interface GenUiReceipt extends GenUiManaged {
  surfaceId: string;
  phase: 'stored' | 'bound' | 'drawn' | 'actionReady' | 'error';
  code?: string;
}
export interface GenUiActionEvent {nodeId: string; event: 'press' | 'longPress'; action: string; params: string}
export type NativeStamp = GenUiManaged & {surfaceId: string; leaseId: string};
export interface ManagedGenUiNative extends GenUiNative {
  genuiAstAcquire?: (surfaceId: string, bindingId: string, mountEpoch: number) => string;
  genuiAstManagedCommitBytes?: (surfaceId: string, lease: string, renderRev: number, bytes: Uint8Array) => string;
  genuiAstManagedReset?: (surfaceId: string, lease: string) => string;
  genuiAstRelease?: (surfaceId: string, lease: string) => string;
}

const counter = (n: number) => Number.isSafeInteger(n) && n >= 0;
const read = (fn: () => string) => {
  try {
    const result = JSON.parse(fn());
    if (typeof result?.ok === 'boolean') return result as {ok: boolean; leaseId?: string; code?: string};
  } catch { /* native runtime unavailable */ }
  return {ok: false, code: 'NATIVE_ERROR'};
};

function object(value: GenUiValue | undefined): {[key: string]: GenUiValue} | undefined {
  return value && !Array.isArray(value) && typeof value === 'object' ? value : undefined;
}

/** One lease per mount. Only this APK's bridge creates the binary frame. No fallback to the
 * unleased legacy writer, even if a newer JS bundle finds an older native module. */
export function createManagedGenUiBridge(native: ManagedGenUiNative | null | undefined, surfaceId: string,
  bindingId: string, mountEpoch: number) {
  let leaseId: string | undefined;
  let bridge: GenUiAstBridge | undefined;
  let shown: GenUiTree | undefined;
  let revision = -1;
  let writing = -1;
  const listeners = new Set<() => void>();

  const matches = (stamp: NativeStamp) => leaseId !== undefined && leaseId === stamp.leaseId
    && stamp.surfaceId === surfaceId && stamp.bindingId === bindingId && stamp.mountEpoch === mountEpoch
    && revision >= 0 && stamp.renderRev === revision && !!shown;

  return {
    get leaseId() { return leaseId; },
    getLease: () => leaseId,
    subscribe: (listener: () => void) => {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
    get revision() { return revision; },
    acquire() {
      if (!surfaceId.startsWith('livecap/') || !bindingId.trim() || !counter(mountEpoch)) return {ok: false, code: 'BAD_TARGET'};
      if (!native?.genuiAstAcquire || !native.genuiAstManagedCommitBytes || !native.genuiAstManagedReset || !native.genuiAstRelease) {
        return {ok: false, code: 'UNSUPPORTED_HOST'};
      }
      if (leaseId) return {ok: false, code: 'LEASE_BUSY'};
      const result = read(() => native.genuiAstAcquire!(surfaceId, bindingId, mountEpoch));
      if (!result.ok || !result.leaseId) return {ok: false, code: result.code ?? 'NATIVE_RESULT'};
      const token = result.leaseId;
      leaseId = token;
      bridge = createGenUiAstBridge({
        genuiAstCommitBytes: (id, frame) => native.genuiAstManagedCommitBytes!(id, token, writing, frame),
      }, surfaceId);
      for (const listener of listeners) listener();
      return {ok: true, leaseId};
    },
    release() {
      const token = leaseId;
      leaseId = undefined;
      bridge = undefined;
      shown = undefined;
      revision = -1;
      if (token) {
        const result = read(() => native!.genuiAstRelease!(surfaceId, token));
        for (const listener of listeners) listener();
        return result;
      }
      return {ok: true};
    },
    reset() {
      const token = leaseId;
      if (!token || !bridge) return {ok: false, code: 'STALE_TARGET'};
      const result = read(() => native!.genuiAstManagedReset!(surfaceId, token));
      if (result.ok) { bridge.reset(); shown = undefined; }
      return result;
    },
    render(next: GenUiTree, renderRev: number) {
      if (!bridge || !leaseId || !counter(renderRev) || renderRev <= revision) return {ok: false, code: 'STALE_TARGET'};
      if (!next.root || !next.nodes[next.root]) return {ok: false, code: 'NO_ROOT'};
      writing = renderRev;
      try {
        const result = bridge.render(next, true);
        if (result?.ok) { shown = next; revision = renderRev; }
        return result ?? {ok: false, code: 'UNSUPPORTED_HOST'};
      } catch {
        return {ok: false, code: 'BAD_TREE'};
      } finally { writing = -1; }
    },
    matches,
    accepts(stamp: NativeStamp & GenUiActionEvent) {
      if (!matches(stamp) || (stamp.event !== 'press' && stamp.event !== 'longPress')) return false;
      const props = shown?.nodes[stamp.nodeId]?.props;
      const binding = object(object(props?.on)?.[stamp.event]);
      if (props?.disabled === true || !binding || binding.action !== stamp.action) return false;
      try { return valueEquals(binding.params ?? {}, JSON.parse(stamp.params)); }
      catch { return false; }
    },
  };
}
