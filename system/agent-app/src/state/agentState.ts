// SPDX-License-Identifier: Apache-2.0
import {AppState} from 'react-native';
import {liveOs} from '../native/liveOsInstall';
import {createStateCells} from '../native/stateCells';
import {createAgentStateKeeper} from './restoreContract';
import {createChatPlaceKeeper} from '../chat/chatHotCutKeeper';
import {stateHandles} from './stateHandles';

/**
 * The app's StateCells (spec §3.4, src/state/restoreContract.ts): restored on first use, kept current by the
 * screens. Inert on web, in the gallery and on an APK without PR B1's StateInstaller (every read is
 * `unavailable`, every write a no-op).
 */
export const stateCells = createStateCells(liveOs);
export const agentState = createAgentStateKeeper(stateCells);
/** The chat's conversation and composer focus (src/chat/chatHotCutKeeper.ts). */
export const chatPlace = createChatPlaceKeeper(stateCells.available() ? agentState : null);
stateHandles.install(chatPlace, stateCells.available() ? agentState : null);

// Throttled writes (focus, stream cursor) land before the app can be frozen or killed in the background.
try {
  AppState.addEventListener('change', state => { if (state !== 'active') agentState.flush(); });
} catch {
  // No AppState (tests, gallery): nothing to flush for.
}
