import {Animated} from 'react-native';
import {requireOptionalNativeModule} from 'expo';
import {createHotCutParticipant, createStateSnapshot, instrumentAnimated, type HotCutNative} from './hotCut';
import {createVoiceHotCut, type VoiceHotCutNative} from './voiceHotCut';
import {stateHandles} from '../state/stateHandles';
import {createChatHotCutKeeper} from '../chat/chatHotCutKeeper';

type Native = HotCutNative & {hotCutEnabled?: () => boolean};

const native = requireOptionalNativeModule<Native>('TakuAgent');

/** Native voice hold (Live Talk, dictation, reply reading, camera/screen share) across the reload. */
export const voiceHotCut = createVoiceHotCut(requireOptionalNativeModule<VoiceHotCutNative>('TakuVoice'));

/** The animation barrier's JS participant for this runtime (see hotCut.ts). */
export const hotCut = createHotCutParticipant(native, {prepare: () => { voiceHotCut.arm(); }, abort: () => { voiceHotCut.disarm(); }});
/** Fine-grained hot-cut state (draft / scroll / current session); no-ops while hot bundles are off. */
export const hotCutState = createStateSnapshot(native);

export function hotBundlesEnabled(): boolean {
  try { return native?.hotCutEnabled?.() === true; } catch { return false; }
}

/** The chat's draft and reading position across a hot cut; inert while hot bundles are off. */
export const chatHotCut = createChatHotCutKeeper(hotCutState, {enabled: hotBundlesEnabled(), holdUnsaved: () => hotCut.beginGesture('editor')});
stateHandles.installDrafts(chatHotCut);

/**
 * Called once from index.ts. Does nothing unless hot bundles are on (a trusted key is installed), so the
 * default build keeps React Native's Animated untouched and never subscribes.
 */
export function installHotCut(): void {
  if (!hotBundlesEnabled()) return;
  instrumentAnimated(Animated as unknown as Record<string, unknown>, hotCut);
  hotCut.listen();
}
