/**
 * The -1 page body served by the hot core's TakuSurfaceBroker (modules/taku-home/surface-broker.contract.json):
 * the global agent's real conversation, the same AgentChatScreen and controller as the conversation
 * Activity, so a user can talk to Taku straight from Home.
 *
 * Taku Home embeds this surface through SurfaceControlViewHost and draws the blurred wallpaper and
 * fade itself, so the root stays see-through apart from the chat's own readability tint. The page
 * shares the one ReactHost with the conversation Activity but no router, so it renders under its own
 * chat host (src/chat/chatHost.ts): no Back, voice focus, window backdrop or native route of its own,
 * route buttons and Activity-only tools open the app instead. Its controller is bound to the
 * `minusOne` surface (src/hooks/agentSurface.ts) for the same reason. The surface runs edge to edge:
 * Home passes the navigation bar it measured as the initial prop `navigationBarBottom` (the chat's
 * bottom safe area), and while the keyboard shows the embedded root is padded by the rest of it
 * (src/minusone/minusOneLayout.ts). Focusing the composer asks Home for the IME (ImeFocusProxy).
 */
import React, {useCallback, useMemo} from 'react';
import {ActivityIndicator, Platform, Pressable, StatusBar, StyleSheet, Text, ToastAndroid, useWindowDimensions, View} from 'react-native';
import {SafeAreaFrameContext, SafeAreaInsetsContext} from 'react-native-safe-area-context';
import {useLocales} from 'expo-localization';
import {languageFor, type Language} from '../i18n';
import {AgentChatScreen} from '../components/AgentChatScreen';
import {useAgentController} from '../hooks/useAgentController';
import {useTakuFonts} from '../theme/useTakuFonts';
import {chatColors, themedStyles, useChatAppearance} from '../chat/chatTheme';
import {InlinePromptContext} from '../chat/InlineButtonRow';
import {ChatHostProvider, useMinusOneChatHost} from '../chat/ChatHostContext';
import {renderChatMarkdown, useChatCardRenderer} from '../chat/chatRenderers';
import {startChatAppearance} from '../native/chatAppearance';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {minusOneInsets} from './minusOneLayout';
import {fusionPage} from '../fusion/fusionPage';
import {minusOnePage} from '../fusion/pageMode';
// The Fusion -1 page (FM-5) registers itself here; it only shows when src/fusion/pageMode.ts says `fusion`.
import '../fusion/page';

// The chat background setting; safe to start again if the conversation Activity already did.
startChatAppearance();

// The Fusion -1 page around the chat (FM-5), registered by the '../fusion/page' import above. Off by default
// (MINUS_ONE_PAGE_MODE = 'classic'): null shows the classic chat alone, as before Fusion.
const FusionPage = minusOnePage(fusionPage());

const copy = {
  en: {openFailed: 'Open Taku to continue', failed: 'The conversation could not be shown here.', open: 'Open Taku'},
  zh: {openFailed: '请打开 Taku 继续', failed: '对话暂时无法在这里显示。', open: '打开 Taku'},
} as const;

/** Initial props of the `MinusOneFeed` surface (TakuSurfaceBrokerService). */
export interface MinusOneFeedProps {
  densityDpi?: number;
  /** The navigation bar under the surface in dp, measured by Home. */
  navigationBarBottom?: number;
}

export default function MinusOneFeedRoot({navigationBarBottom}: MinusOneFeedProps) {
  useHotBundleFirstFrame();
  const language = languageFor(useLocales()[0]?.languageTag);
  const onOpenFailed = useCallback(() => {
    if (Platform.OS === 'android') ToastAndroid.show(copy[language].openFailed, ToastAndroid.SHORT);
  }, [language]);
  const host = useMinusOneChatHost(onOpenFailed);
  return <View style={styles.root}>
    <ChatHostProvider host={host}>
      <MinusOneBoundary language={language} onOpen={host.openConversation}>
        {FusionPage
          ? <FusionPage chat={<MinusOneChat navigationBarBottom={navigationBarBottom}/>} navigationBarBottom={navigationBarBottom}/>
          : <MinusOneChat navigationBarBottom={navigationBarBottom}/>}
      </MinusOneBoundary>
    </ChatHostProvider>
  </View>;
}

function MinusOneChat({navigationBarBottom}: {navigationBarBottom?: number}) {
  const appearance = useChatAppearance();
  const controller = useAgentController({surface: 'minusOne'});
  const [fonts, fontError] = useTakuFonts();
  const {width, height} = useWindowDimensions();
  // No SafeAreaProvider: the embedded window has no system insets of its own (see minusOneLayout).
  const insets = useMemo(() => minusOneInsets(StatusBar.currentHeight, navigationBarBottom), [navigationBarBottom]);
  const frame = useMemo(() => ({x: 0, y: 0, width, height}), [width, height]);
  const renderCard = useChatCardRenderer(controller.session?.id || '', controller.visible);
  return <>
    {/* The tint the conversation Activity's window blur carries, over Home's own blurred wallpaper. */}
    <View pointerEvents="none" style={[StyleSheet.absoluteFill, {backgroundColor: chatColors.backdropTint}]}/>
    {!fonts && !fontError ? <View style={styles.center}><ActivityIndicator color={chatColors.textPrimary}/></View>
      : <SafeAreaFrameContext.Provider value={frame}>
        <SafeAreaInsetsContext.Provider value={insets}>
          <InlinePromptContext.Provider value={controller.onSendPrompt}>
            {/* A background switch remounts the chat's views (not the controller), as in the Activity. */}
            <AgentChatScreen key={appearance} {...controller} renderMarkdown={renderChatMarkdown} renderCard={renderCard}/>
          </InlinePromptContext.Provider>
        </SafeAreaInsetsContext.Provider>
      </SafeAreaFrameContext.Provider>}
  </>;
}

/**
 * A render error must stay on this page: unhandled, it would be fatal for the one JS runtime the
 * conversation Activity, feed cards and panels share. The page then offers the app instead.
 */
class MinusOneBoundary extends React.Component<{language: Language; onOpen: () => void; children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};

  static getDerivedStateFromError() { return {failed: true}; }

  componentDidCatch(error: unknown) { console.warn('MinusOneFeed: the conversation failed to render', error); }

  render() {
    if (!this.state.failed) return this.props.children;
    const text = copy[this.props.language];
    return <View style={styles.center}>
      <Text style={styles.failed}>{text.failed}</Text>
      <Pressable accessibilityRole="button" onPress={() => { this.setState({failed: false}); this.props.onOpen(); }}
        style={({pressed}) => [styles.open, pressed && styles.pressed]}>
        <Text style={styles.openLabel}>{text.open}</Text>
      </Pressable>
    </View>;
  }
}

// Themed: the chat background setting may switch while the page is up.
const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1, backgroundColor: 'transparent'},
  center: {flex: 1, alignItems: 'center', justifyContent: 'center', gap: 16, paddingHorizontal: 24},
  failed: {color: chatColors.textPrimary, fontSize: 15, textAlign: 'center'},
  open: {paddingHorizontal: 20, paddingVertical: 10, borderRadius: 20, backgroundColor: chatColors.fillControl},
  openLabel: {color: chatColors.textPrimary, fontSize: 15},
  pressed: {opacity: 0.7},
}));
