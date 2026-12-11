/**
 * The live desktop's handle on Taku Home: `home.listApps()`, `home.launchApp(…)`, … over the
 * `TakuHomeBridge` native module (contract and parsing: ./homeBridgeContract). On an APK without the
 * module (or off-device) it is the in-memory mock, so the page still renders.
 */
import {requireOptionalNativeModule} from 'expo';
import {createHomeBridge, type HomeBridgeNative} from './homeBridgeContract';

export type {HomeApp, HomeBridge, HomeResult, PackageChange, PackagesChangedEvent, Subscription} from './homeBridgeContract';
export type {LiveAppTool} from './homeBridgeContract';
export {LIVE_APP_TOOLS, appKey, createHomeBridge, createMockHomeBridge, parseLiveAppTool} from './homeBridgeContract';

export const home = createHomeBridge(requireOptionalNativeModule<HomeBridgeNative>('TakuHomeBridge'));
