import React from 'react';
import {Platform, View, type ViewProps} from 'react-native';
import {requireNativeView} from 'expo';
import type {MirrorFrameState, MirrorSwipeInput, MirrorTapInput} from '../model/workspaceMirror';

export type MirrorInputEvent = {nativeEvent: MirrorTapInput | MirrorSwipeInput};
export type MirrorFrameStateEvent = {nativeEvent: {state: MirrorFrameState; width: number; height: number}};

export type WorkspaceMirrorProps = ViewProps & {
  threadId: string;
  screenKey: string;
  generation: string;
  interactive: boolean;
  active: boolean;
  onMirrorInput?: (event: MirrorInputEvent) => void;
  onFrameState?: (event: MirrorFrameStateEvent) => void;
};

const NativeWorkspaceMirror: React.ComponentType<WorkspaceMirrorProps> | null =
  Platform.OS === 'android' ? requireNativeView<WorkspaceMirrorProps>('TakuAgent', 'WorkspaceMirrorView') : null;

/**
 * In-app live view of a phone background workspace screen (`WorkspaceMirrorView` in
 * `modules/taku-agent`). Off-Android it renders an empty container View.
 */
export function WorkspaceMirror({
  threadId,
  screenKey,
  generation,
  interactive,
  active,
  onMirrorInput,
  onFrameState,
  ...rest
}: WorkspaceMirrorProps) {
  if (!NativeWorkspaceMirror) {
    return <View {...rest}/>;
  }
  return <NativeWorkspaceMirror
    {...rest}
    threadId={threadId}
    screenKey={screenKey}
    generation={generation}
    interactive={interactive}
    active={active}
    onMirrorInput={onMirrorInput}
    onFrameState={onFrameState}
  />;
}
