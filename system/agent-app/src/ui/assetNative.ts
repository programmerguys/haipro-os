/** Bundled asset text through the `TakuHome` native module (modules/taku-home); null on web and in tests. */
import {requireOptionalNativeModule} from 'expo';

const nativeModule = requireOptionalNativeModule<{readAssetText(path: string): string | null}>('TakuHome');

export function readAssetText(path: string): string | null {
  try { return nativeModule?.readAssetText(path) ?? null; } catch { return null; }
}
