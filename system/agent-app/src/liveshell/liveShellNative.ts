import {requireOptionalNativeModule} from 'expo';
import {createNotificationBridge, type NotificationNative} from './NotificationBridge';
import {createOverlayWindow, type OverlayNative} from './OverlayWindowBridge';
import {createSystemControl, type SystemControlNative} from './SystemControlBridge';

/**
 * The live shell's three native bridges (Wave 2B), bound once. Inert on web, in the gallery and on APKs without the
 * modules: every call answers its `unavailable` value instead of throwing.
 */
export const sys = createSystemControl(requireOptionalNativeModule<SystemControlNative>('TakuSystemControl'));
export const notif = createNotificationBridge(requireOptionalNativeModule<NotificationNative>('TakuNotifications'));
export const overlay = createOverlayWindow(requireOptionalNativeModule<OverlayNative>('TakuOverlayWindow'));
