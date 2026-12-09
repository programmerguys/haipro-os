import React, {useLayoutEffect, useMemo} from 'react';
import {Platform, type ViewProps} from 'react-native';
import {requireNativeView, requireOptionalNativeModule} from 'expo';
import {createGenUiAstBridge, type GenUiNative} from './genuiAstPatch';
import type {GenUiTree} from './genuiAstProtocol';

export interface GenUiActionEvent {nodeId: string; event: 'press' | 'longPress'; action: string; params: string}

type NativeProps = ViewProps & {surfaceId: string; onAction?: (event: {nativeEvent: GenUiActionEvent}) => void};

const NativeSurface: React.ComponentType<NativeProps> | null =
  Platform.OS === 'android' ? requireNativeView<NativeProps>('TakuAgent', 'GenUiSurfaceView') : null;
const native = Platform.OS === 'android' ? requireOptionalNativeModule<GenUiNative>('TakuAgent') : null;

export type GenUiSurfaceProps = ViewProps & {
  /** Stable id of the surface (`minus-one/weather`, `capsule/sync`, …); one tree per id. */
  surfaceId: string;
  tree: GenUiTree;
  onAction?: (event: GenUiActionEvent) => void;
};

/**
 * L1 GenUI surface: the card body is native Views fed by binary AST patches (genuiAstCompiler), so a
 * layout, style or copy change needs no JS bundle, no Hermes compile and no React reconciliation of
 * the card. Renders nothing where the native module is missing (web, gallery, an older APK).
 */
export function GenUiSurface({surfaceId, tree, onAction, ...props}: GenUiSurfaceProps) {
  const bridge = useMemo(() => createGenUiAstBridge(native, surfaceId), [surfaceId]);
  // Layout effect: the frame reaches the native store in the same commit that mounts or updates the
  // host view, before the paint. A passive effect would run after it, so every change (and the first
  // mount) would show one frame late.
  useLayoutEffect(() => {
    const result = bridge.render(tree);
    if (result && !result.ok) console.warn('[genui-ast] frame refused', surfaceId, result.code);
  }, [bridge, surfaceId, tree]);
  if (!NativeSurface) return null;
  return <NativeSurface {...props} surfaceId={surfaceId} onAction={onAction ? (event) => onAction(event.nativeEvent) : undefined}/>;
}
