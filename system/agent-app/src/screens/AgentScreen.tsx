import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, StyleSheet, View} from 'react-native';
import {useLocalSearchParams} from 'expo-router';
import ChatProgram from '../livemdx/Chat';
import {AgentChatScreen} from '../components/AgentChatScreen';
import {useAgentController} from '../hooks/useAgentController';
import {useTakuFonts} from '../theme/useTakuFonts';
import {chatColors, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {InlinePromptContext} from '../chat/InlineButtonRow';
import {RouterChatHost} from '../chat/RouterChatHost';
import {renderChatMarkdown, useChatCardRenderer} from '../chat/chatRenderers';
import {collapseToIsland, launchDraft, onDraft} from '../native/agent';
import {appendHomeDrafts} from '../chat/homeDraft';

// A visual error must never restart the controller or replace its live thread.
class ChatViewBoundary extends React.Component<{children: React.ReactNode; fallback: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  render() { return this.state.failed ? this.props.fallback : this.props.children; }
}

export default function AgentScreen() {
  const appearance = useChatAppearance();
  // The Panels page's menu button comes back here with the sidebar open.
  const {sidebar, plugin} = useLocalSearchParams<{sidebar?: string; plugin?: string}>();
  const controller = useAgentController();
  // The controller owns the one surface signal: the app is in front and the conversation Activity
  // is started, so a chat still mounted behind Taku Home reports hidden and its cards go quiet.
  const {visible: conversationVisible} = controller;
  const [fonts, fontError] = useTakuFonts();
  const threadId = controller.session?.id || '';
  const {loading, busy, draft, onDraftChange, draftRevision, onAddPlugin} = controller;
  // Chat with Taku from the Plugin Market: attach that plugin to the next message once, when the draft is ready.
  const attachedPlugin = useRef('');
  useEffect(() => {
    if (!plugin || attachedPlugin.current === plugin || loading || busy || draftRevision === null) return;
    attachedPlugin.current = plugin;
    onAddPlugin(plugin);
  }, [plugin, loading, busy, draftRevision, onAddPlugin]);
  // Ask-Taku from Home arrives as editable composer text; it is never sent automatically.
  // Each request is queued once, applied once after the session has loaded, then dropped, so
  // the user may edit or delete it freely and later requests never repeat it (issue #35).
  const [initialDrafts] = useState<string[]>(() => {
    const text = launchDraft();
    return text.trim() ? [text] : [];
  });
  const pendingDrafts = useRef(initialDrafts);
  const [draftArrivals, setDraftArrivals] = useState(0);
  useEffect(() => {
    const receiveDraft = () => {
      const text = launchDraft();
      if (!text.trim()) return;
      pendingDrafts.current = [...pendingDrafts.current, text];
      setDraftArrivals(count => count + 1);
    };
    const subscription = onDraft(receiveDraft);
    receiveDraft();
    return () => subscription.remove();
  }, []);
  useEffect(() => {
    if (!pendingDrafts.current.length || loading || busy) return;
    const incoming = pendingDrafts.current;
    // Keep whatever the user had already typed; append rather than replace it.
    if (onDraftChange(appendHomeDrafts(draft, incoming))) pendingDrafts.current = [];
  }, [draftArrivals, loading, busy, draft, onDraftChange]);
  const renderCard = useChatCardRenderer(threadId, conversationVisible);
  // Collapse (2-1 → 1-1): the home island continues this thread; without Taku Home, just hide.
  const {onClose} = controller;
  const collapse = useCallback(() => { collapseToIsland(threadId).catch(onClose); }, [threadId, onClose]);
  if (!fonts && !fontError) return <View style={styles.loading}><ActivityIndicator color={chatColors.textPrimary}/></View>;
  // A background switch remounts the chat's views (not the controller, so the draft and thread stay),
  // so every surface, the native window tint included, takes the new palette at once.
  // Inline `prompt:` micro-buttons in replies send through the controller, like a typed message.
  const viewProps = {...controller, renderMarkdown: renderChatMarkdown, renderCard, onCollapse: collapse,
    initialSidebar: sidebar === '1'};
  const stockChat = <AgentChatScreen key={appearance} {...viewProps} />;
  return <RouterChatHost><InlinePromptContext.Provider value={controller.onSendPrompt}>
    {ChatProgram ? (
      <ChatViewBoundary key={appearance} fallback={stockChat}>
        <ChatProgram {...viewProps} stockChat={stockChat} />
      </ChatViewBoundary>
    ) : stockChat}
  </InlinePromptContext.Provider></RouterChatHost>;
}

const styles = themedStyles(() => StyleSheet.create({loading: {flex: 1, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.backdropFallback}}));
