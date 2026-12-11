/**
 * Binds the lock canvas and system tools contracts to their native modules when the APK ships them
 * (`TakuLockCanvas`, `TakuSysApps`); otherwise both are the in-memory mocks, so the pages still render
 * off-device and on older APKs. Contracts and parsing live in ./LockCanvasBridge and ./SysAppsBridge.
 */
import {requireOptionalNativeModule} from 'expo';
import {createLockCanvasBridge, type LockCanvasNative} from './LockCanvasBridge';
import {createSysAppsBridge, type SysAppsNative} from './SysAppsBridge';

export const lockCanvas = createLockCanvasBridge(requireOptionalNativeModule<LockCanvasNative>('TakuLockCanvas'));
export const sysApps = createSysAppsBridge(requireOptionalNativeModule<SysAppsNative>('TakuSysApps'));
