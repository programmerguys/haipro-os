import {AppRegistry, Platform} from 'react-native';
import 'expo-router/entry';
import FeedCardRoot from './src/feed/FeedCardRoot';
import PanelRoot from './src/panels/PanelRoot';
import MinusOneFeedRoot from './src/minusone/MinusOneFeedRoot';
import {feedGenerationTask} from './src/feed/feedGenerationTask';
import {installHmrProbe} from './src/native/hmrProbe';
import {installImmediateReactRefresh} from './src/native/hmrFastRefresh';
import {installHotCut} from './src/native/hotCutInstall';

// Dev-only Fast Refresh latency probe (M1.2) + immediate update-done refresh flush (Fable 5.2 PR-4).
if (__DEV__) {
  installHmrProbe();
  installImmediateReactRefresh();
}
// L2 hot cut (M1.3): animation barrier participant + Animated tracking; a no-op unless hot bundles are on.
installHotCut();

// Taku Home hosts one React surface per feed card and per panel page (modules/taku-home/CONTRACT.md).
AppRegistry.registerComponent('TakuFeedCard', () => FeedCardRoot);
AppRegistry.registerComponent('TakuPanel', () => PanelRoot);
// The embedded -1 page (opt-in on Home); served by TakuSurfaceBroker on this same React host.
AppRegistry.registerComponent('MinusOneFeed', () => MinusOneFeedRoot);
if (Platform.OS === 'android') {
  AppRegistry.registerHeadlessTask('TakuFeedGeneration', () => feedGenerationTask);
}
