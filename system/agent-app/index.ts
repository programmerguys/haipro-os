import {AppRegistry} from 'react-native';
import 'expo-router/entry';
import MinusOneChatRoot from './src/minusone/MinusOneChatRoot';
import LiveHomeRoot from './src/livehome/LiveHomeRoot';
import LiveLockCanvasRoot from './src/liveapps/LiveLockCanvasRoot';
import LiveSysAppsRoot from './src/liveapps/LiveSysAppsRoot';
import LiveControlCenterRoot from './src/liveshell/LiveControlCenterRoot';
import LiveIslandRoot from './src/liveshell/LiveIslandRoot';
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

// Living OS: no prefab Feed cards or Panel pages. The conversation (the app's router root and the -1 page) plus the
// live shell, every surface of which an Agent rewrites through liveui/* and feeds through the live data bus.
//
// The embedded -1 page (opt-in on Home); served by TakuSurfaceBroker on this same React host. The registered name
// stays `MinusOneFeed`: it is the native surface contract (modules/taku-home/surface-broker.contract.json).
AppRegistry.registerComponent('MinusOneFeed', () => MinusOneChatRoot);
// The live main desktop (opt-in on Home, files/live_home_surface); Home's native desktop is its fallback.
AppRegistry.registerComponent('LiveHomeRoot', () => LiveHomeRoot);
// Live lock-screen information canvas (never the unlock itself: Keyguard, calls and emergency stay native)
// and Taku's own system tools (clock / calc / read-only files / live settings). Both fall back to mocks
// until an APK ships their host modules (TakuLockCanvas, TakuSysApps).
AppRegistry.registerComponent('LiveLockCanvasRoot', () => LiveLockCanvasRoot);
AppRegistry.registerComponent('LiveSysAppsRoot', () => LiveSysAppsRoot);
// The live shell's control center / notification shade (Wave 2B), hosted by native's touch-pass-through overlay window.
AppRegistry.registerComponent('LiveControlCenter', () => LiveControlCenterRoot);
// The resident live island under the camera cutout, in its own pass-through band window (LiveIslandLauncher.kt).
AppRegistry.registerComponent('LiveIsland', () => LiveIslandRoot);
