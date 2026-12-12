/**
 * The live subpages registry (./subpageModel.ts). Empty as shipped: the live desktop is the stock one, one page of
 * icons and nothing else.
 *
 * To add a board the user can swipe to (a flight, a focus session, a morning brief), an agent writes a new file in
 * this folder, e.g. `src/livehome/subpages/FlightBoard.tsx`:
 *
 *   import React from 'react';
 *   import {Text, View} from 'react-native';
 *   import {useLiveData} from '../../liveshell/useLiveData';
 *   import type {LiveSubpageProps} from './subpageModel';
 *   export default function FlightBoard({topInset}: LiveSubpageProps) {
 *     const flight = useLiveData('trip.flight', {code: '—', gate: '—'});
 *     return <View style={{flex: 1, paddingTop: topInset}}><Text>{flight.code} · {flight.gate}</Text></View>;
 *   }
 *
 * then registers it here and runs `liveui/apply`:
 *
 *   import FlightBoard from './FlightBoard';
 *   export const liveSubpages: readonly LiveSubpage[] = [
 *     {id: 'flight', title: '航班', placement: 'after', component: FlightBoard},
 *   ];
 *
 * `before` puts the page left of the icons, `after` right of them; the icon page itself never changes. Each page
 * runs inside its own error boundary: a page that throws shows a small fallback card, the desktop keeps working.
 * To remove a board, delete its entry here and its file (`liveui/write {delete: true}`), then `liveui/apply`;
 * `liveui/undo` / `liveui/revert` take both back in one step.
 */
import type {LiveSubpage} from './subpageModel';

export const liveSubpages: readonly LiveSubpage[] = [];
