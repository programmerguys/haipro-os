import {requireOptionalNativeModule} from 'expo';
import {createLiveDataStore, type LiveDataNative} from './liveDataStore';
import {createNotificationBridge, type NotificationNative} from './NotificationBridge';
import {createOverlayWindow, type OverlayNative} from './OverlayWindowBridge';
import {createSystemControl, type SystemControlNative} from './SystemControlBridge';

/**
 * The live shell's native bridges (Wave 2B + the Living OS primitives), bound once. Inert on web, in the gallery and on APKs without the
 * modules: every call answers its `unavailable` value instead of throwing.
 */
export const sys = createSystemControl(requireOptionalNativeModule<SystemControlNative>('TakuSystemControl'));
export const notif = createNotificationBridge(requireOptionalNativeModule<NotificationNative>('TakuNotifications'));
export const overlay = createOverlayWindow(requireOptionalNativeModule<OverlayNative>('TakuOverlayWindow'));
/** The resident island's own band window (TakuLiveIsland): the same contract as `overlay`, a different window. */
export const islandWindow = createOverlayWindow(requireOptionalNativeModule<OverlayNative>('TakuLiveIsland'));
/** The live data bus (TakuLiveData); in memory only where the module is absent. */
export const liveData = createLiveDataStore(requireOptionalNativeModule<LiveDataNative>('TakuLiveData'));
