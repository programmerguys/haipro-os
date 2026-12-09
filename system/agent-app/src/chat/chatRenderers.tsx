import React, {useCallback} from 'react';
import {GenUiCard} from '../components/GenUiCard';
import {AgentMarkdown} from '../native/Markdown';
import type {Language} from '../i18n';
import type {CardDemand} from './cardDemand';
import type {MessagePart} from '../model/session';

/** Reply text, streamed while [active]; shared by every window that shows a conversation. */
export const renderChatMarkdown = (text: string, active: boolean, itemId: string) => <AgentMarkdown key={itemId} text={text} active={active} scope={itemId}/>;

/**
 * Generated cards in [threadId]. A card holds a native reader only while its conversation shows
 * ([visible]) and its row is in demand; a row just off screen is preload, which the coordinator
 * drops before visible demand.
 */
export function useChatCardRenderer(threadId: string, visible: boolean) {
  return useCallback((part: MessagePart, cardLanguage: Language, demand: CardDemand) => part.card && threadId
    ? <GenUiCard threadId={threadId} presentation={part.card} superseded={part.superseded} language={cardLanguage}
      active={visible && demand !== null} preload={demand === 'preload'}/>
    : null, [visible, threadId]);
}
