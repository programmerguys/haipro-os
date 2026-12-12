import React, {useLayoutEffect, useMemo, useRef, useSyncExternalStore} from 'react';
import {Platform, type ViewProps} from 'react-native';
import {requireNativeView, requireOptionalNativeModule} from 'expo';
import {createGenUiAstBridge} from './genuiAstPatch';
import {createManagedGenUiBridge, type GenUiActionEvent, type GenUiManaged, type GenUiReceipt,
  type ManagedGenUiNative, type NativeStamp} from './genuiManaged';
import type {GenUiTree} from './genuiAstProtocol';

export type {GenUiActionEvent, GenUiManaged, GenUiReceipt} from './genuiManaged';

type NativeProps = ViewProps & {
  surfaceId: string;
  writerLease?: string;
  onAction?: (event: {nativeEvent: GenUiActionEvent & NativeStamp}) => void;
  onReceipt?: (event: {nativeEvent: GenUiReceipt & NativeStamp}) => void;
};

function loadSurface(): React.ComponentType<NativeProps> | null {
  if (Platform.OS !== 'android') return null;
  try { return requireNativeView<NativeProps>('TakuAgent', 'GenUiSurfaceView'); }
  catch { return null; }
}
const NativeSurface = loadSurface();
const native = requireOptionalNativeModule<ManagedGenUiNative>('TakuAgent');

export type GenUiSurfaceProps = ViewProps & {
  /** Stable id of the surface. The livecap/ prefix requires a writer lease. */
  surfaceId: string;
  tree: GenUiTree;
  onAction?: (event: GenUiActionEvent) => void;
  managed?: GenUiManaged;
  onReceipt?: (receipt: GenUiReceipt) => void;
};

/** The native card body receives binary AST changes. Do not remount on renderRev changes. */
export function GenUiSurface({surfaceId, tree, managed, onAction, onReceipt, ...props}: GenUiSurfaceProps) {
  const bridge = useMemo(() => createGenUiAstBridge(native, surfaceId), [surfaceId]);
  const leased = managed !== undefined;
  useLayoutEffect(() => {
    if (leased) return;
    const result = bridge.render(tree);
    if (result && !result.ok) console.warn('[genui-ast] frame refused', surfaceId, result.code);
  }, [bridge, surfaceId, tree, leased]);
  if (managed) {
    return <ManagedSurface {...props} key={JSON.stringify([surfaceId, managed.bindingId, managed.mountEpoch])}
      surfaceId={surfaceId} tree={tree} managed={managed} onAction={onAction} onReceipt={onReceipt}/>;
  }
  if (!NativeSurface) return null;
  return <NativeSurface {...props} surfaceId={surfaceId} onAction={onAction ? event => onAction(event.nativeEvent) : undefined}/>;
}

function ManagedSurface({surfaceId, tree, managed, onAction, onReceipt, ...props}: GenUiSurfaceProps & {managed: GenUiManaged}) {
  const {bindingId, mountEpoch, renderRev} = managed;
  const controller = useMemo(() => createManagedGenUiBridge(NativeSurface ? native : null, surfaceId, bindingId, mountEpoch),
    [surfaceId, bindingId, mountEpoch]);
  const lease = useSyncExternalStore(controller.subscribe, controller.getLease, controller.getLease);
  const callback = useRef(onReceipt);
  const initialRev = useRef(renderRev);
  useLayoutEffect(() => { callback.current = onReceipt; }, [onReceipt]);

  useLayoutEffect(() => {
    const result = controller.acquire();
    if (!result.ok) {
      callback.current?.({surfaceId, bindingId, mountEpoch, renderRev: initialRev.current, phase: 'error', code: result.code});
      return;
    }
    return () => { controller.release(); };
  }, [controller, bindingId, mountEpoch, surfaceId]);

  useLayoutEffect(() => {
    if (!controller.leaseId || controller.revision === renderRev) return;
    const result = controller.render(tree, renderRev);
    callback.current?.({surfaceId, bindingId, mountEpoch, renderRev, phase: result.ok ? 'stored' : 'error', code: result.code});
  }, [controller, surfaceId, bindingId, mountEpoch, renderRev, tree]);

  if (!NativeSurface || !lease) return null;
  return <NativeSurface {...props} surfaceId={surfaceId} writerLease={lease} onReceipt={({nativeEvent}) => {
    if (renderRev !== nativeEvent.renderRev || !controller.matches(nativeEvent)) return;
    onReceipt?.({surfaceId, bindingId, mountEpoch, renderRev, phase: nativeEvent.phase, code: nativeEvent.code});
  }} onAction={({nativeEvent}) => {
    if (!onAction || renderRev !== nativeEvent.renderRev || !controller.accepts(nativeEvent)) return;
    const {nodeId, event, action, params} = nativeEvent;
    onAction({nodeId, event, action, params});
    // Receipt of an actual callback. The caller must still check the broker result separately.
    onReceipt?.({surfaceId, bindingId, mountEpoch, renderRev, phase: 'actionReady'});
  }}/>;
}
