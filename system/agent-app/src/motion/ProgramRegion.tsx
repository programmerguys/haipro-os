import React, {memo, useCallback, useState} from 'react';
import {Platform, type ViewProps} from 'react-native';
import {requireNativeView, requireOptionalNativeModule} from 'expo';

type Target = 'feed' | 'feed.end' | 'chat';
type Height = {nativeEvent: {height: number}};
type Props = ViewProps & {target: Target; onRegionHeight(event: Height): void};

const host = Platform.OS === 'android' && requireOptionalNativeModule<{regionHost?: () => boolean}>('TakuAgent');
const Native = host && host.regionHost?.() ? requireNativeView<Props>('TakuAgent', 'RegionProgramView') : null;

/** This view is always mounted. A program update never re-keys the enclosing conversation or list. */
export const ProgramRegion = memo(function ProgramRegion({target, gap, onOccupied}: {target: Target; gap: number; onOccupied?: (value: boolean) => void}) {
  const [height, setHeight] = useState(0);
  const resize = useCallback((event: Height) => {
    setHeight(event.nativeEvent.height);
    onOccupied?.(event.nativeEvent.height > 0);
  }, [onOccupied]);
  if (!Native) return null;
  return <Native target={target} onRegionHeight={resize} collapsable={false}
    style={{height: Math.max(1, height), marginBottom: height ? 0 : -gap - 1, alignSelf: 'stretch'}}/>;
});
