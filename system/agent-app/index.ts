import {AppRegistry, Platform} from 'react-native';
import 'expo-router/entry';
import FeedCardRoot from './src/feed/FeedCardRoot';
import PanelRoot from './src/panels/PanelRoot';
import MinusOneFeedRoot from './src/minusone/MinusOneFeedRoot';
import LiveHomeRoot from './src/livehome/LiveHomeRoot';
import LiveLockCanvasRoot from './src/liveapps/LiveLockCanvasRoot';
import LiveSysAppsRoot from './src/liveapps/LiveSysAppsRoot';
import LiveControlCenterRoot from './src/liveshell/LiveControlCenterRoot';
import {feedGenerationTask} from './src/feed/feedGenerationTask';
import {installHotCut} from './src/native/hotCutInstall';

// Dev-only Fast Refresh latency probe (M1.2) + immediate update-done refresh flush (Fable 5.2 PR-4).
// Required inside `if (__DEV__)` so production bundles drop both modules completely.
if (__DEV__) {
  // eslint-disable-next-line @typescript-eslint/no-require-imports
  (require('./src/native/hmrProbe') as typeof import('./src/native/hmrProbe')).installHmrProbe();
  // eslint-disable-next-line @typescript-eslint/no-require-imports
  (require('./src/native/hmrFastRefresh') as typeof import('./src/native/hmrFastRefresh')).installImmediateReactRefresh();
}
// L2 hot cut (M1.3): animation barrier participant + Animated tracking; a no-op unless hot bundles are on.
installHotCut();

// Taku Home hosts one React surface per feed card and per panel page (modules/taku-home/CONTRACT.md).
AppRegistry.registerComponent('TakuFeedCard', () => FeedCardRoot);
AppRegistry.registerComponent('TakuPanel', () => PanelRoot);
// The embedded -1 page (opt-in on Home); served by TakuSurfaceBroker on this same React host.
AppRegistry.registerComponent('MinusOneFeed', () => MinusOneFeedRoot);
// The live main desktop (opt-in on Home, files/live_home_surface); Home's native desktop is its fallback.
AppRegistry.registerComponent('LiveHomeRoot', () => LiveHomeRoot);
// Live lock-screen information canvas (never the unlock itself: Keyguard, calls and emergency stay native)
// and Taku's own system tools (clock / calc / read-only files / live settings). Both fall back to mocks
// until an APK ships their host modules (TakuLockCanvas, TakuSysApps).
AppRegistry.registerComponent('LiveLockCanvasRoot', () => LiveLockCanvasRoot);
AppRegistry.registerComponent('LiveSysAppsRoot', () => LiveSysAppsRoot);
// The live shell's control center / notification shade (Wave 2B), hosted by native's touch-pass-through overlay window.
AppRegistry.registerComponent('LiveControlCenter', () => LiveControlCenterRoot);
if (Platform.OS === 'android') {
  AppRegistry.registerHeadlessTask('TakuFeedGeneration', () => feedGenerationTask);
}
