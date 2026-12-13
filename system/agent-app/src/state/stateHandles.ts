// SPDX-License-Identifier: Apache-2.0
import type {ChatPlaceKeeper, ChatHotCutKeeper} from '../chat/chatHotCutKeeper';
import type {AgentStateKeeper} from './restoreContract';

/**
 * Late-bound handles to the app's StateCells keepers, for modules that must not import the native binding
 * (src/state/agentState.ts pulls in Expo): the conversation controller is loaded by node tests with stubbed
 * natives. agentState.ts installs the handles when it is evaluated, which is before any screen renders (the chat
 * screen and the root layout import it statically); until then, and in tests, both are null and callers no-op.
 */
let drafts: ChatHotCutKeeper | null = null;
const handles: {place: ChatPlaceKeeper | null; keeper: AgentStateKeeper | null} = {place: null, keeper: null};

export const stateHandles = {
  install(place: ChatPlaceKeeper | null, keeper: AgentStateKeeper | null): void {
    handles.place = place;
    handles.keeper = keeper;
  },
  installDrafts(chat: ChatHotCutKeeper | null): void { drafts = chat; },
  drafts: (): ChatHotCutKeeper | null => drafts,
  place: (): ChatPlaceKeeper | null => handles.place,
  keeper: (): AgentStateKeeper | null => handles.keeper,
};
