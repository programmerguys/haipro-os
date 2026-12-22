import {useCallback} from 'react';
import {View} from 'react-native';
import {dark} from '../livekit';
import type {DesktopProps} from './desktopContract';

export default function Desktop(props: DesktopProps) {
  const open = useCallback(() => props.openAllApps(), [props.openAllApps]);
  return <View style={{flex: 1, backgroundColor: dark.bg}} onAccessibilityTap={open} />;
}
