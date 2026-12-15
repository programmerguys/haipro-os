import {Animated} from 'react-native';
import {requireOptionalNativeModule} from 'expo';
import {createHotCutParticipant, createStateSnapshot, instrumentAnimated, type HotCutNative} from './hotCut';
import {createVoiceHotCut, type VoiceHotCutNative} from './voiceHotCut';
import {createChatHotCutKeeper} from '../chat/chatHotCutKeeper';
import {CUT_MARKER, cutMarker} from '../livehome/hotReloadModel';

type Native = HotCutNative & {hotCutEnabled?: () => boolean};

const native = requireOptionalNativeModule<Native>('TakuAgent');

/** Native voice hold (Live Talk, dictation, reply reading, camera/screen share) across the reload. */
export const voiceHotCut = createVoiceHotCut(requireOptionalNativeModule<VoiceHotCutNative>('TakuVoice'));

/** The animation barrier's JS participant for this runtime (see hotCut.ts). */
// prepare also leaves the "a hot cut is coming" marker, so the next runtime's first layout changes animate
// (src/livehome/HotReload.tsx useHotCutTransition); abort takes it back.
export const hotCut = createHotCutParticipant(native, {
  prepare: () => { voiceHotCut.arm(); hotCutState.savePosition(CUT_MARKER, cutMarker(Date.now())); },
  abort: () => { voiceHotCut.disarm(); hotCutState.savePosition(CUT_MARKER, null); },
});
/** Fine-grained hot-cut state (draft / scroll / current session); no-ops while hot bundles are off. */
export const hotCutState = createStateSnapshot(native);

function hotBundlesEnabled(): boolean {
  try { return native?.hotCutEnabled?.() === true; } catch { return false; }
}

/** The chat's draft and reading position across a hot cut; inert while hot bundles are off. */
export const chatHotCut = createChatHotCutKeeper(hotCutState, {enabled: hotBundlesEnabled()});

/**
 * Called once from index.ts. Does nothing unless hot bundles are on (a trusted key is installed), so the
 * default build keeps React Native's Animated untouched and never subscribes.
 */
export function installHotCut(): void {
  if (!hotBundlesEnabled()) return;
  instrumentAnimated(Animated as unknown as Record<string, unknown>, hotCut);
  hotCut.listen();
}
