/**
 * The tasks the conversation on screen already shows as standalone timeline cards (chat/StandaloneDelegationCard).
 * A reply that dispatched one of them leaves it out of its own inline cards, so a dispatch is never drawn twice.
 */
import {createContext} from 'react';

export const StandaloneTaskIds = createContext<ReadonlySet<string>>(new Set());
