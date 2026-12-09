import {requireOptionalNativeModule} from 'expo';
import {createLiveOs, type LiveOsNative} from './liveOs';

/** The app's one Live-OS handle (see liveOs.ts); inert on web, in the gallery and on APKs older than PR A0. */
export const liveOs = createLiveOs(requireOptionalNativeModule<LiveOsNative>('TakuAgent'));
