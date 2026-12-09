import {AppRegistry, Platform} from 'react-native';
import 'expo-router/entry';
import FeedCardRoot from './src/feed/FeedCardRoot';
import PanelRoot from './src/panels/PanelRoot';
import {feedGenerationTask} from './src/feed/feedGenerationTask';
import {installHmrProbe} from './src/native/hmrProbe';
import {installHotCut} from './src/native/hotCutInstall';

// Dev-only Fast Refresh latency probe (HOT_RELOAD_EXECUTION_CONTRACT.md, M1.2): logs receive -> commit -> frame.
if (__DEV__) installHmrProbe();
// L2 hot cut (M1.3): animation barrier participant + Animated tracking; a no-op unless hot bundles are on.
installHotCut();

// Taku Home hosts one React surface per feed card and per panel page (modules/taku-home/CONTRACT.md).
AppRegistry.registerComponent('TakuFeedCard', () => FeedCardRoot);
AppRegistry.registerComponent('TakuPanel', () => PanelRoot);
if (Platform.OS === 'android') {
  AppRegistry.registerHeadlessTask('TakuFeedGeneration', () => feedGenerationTask);
}
