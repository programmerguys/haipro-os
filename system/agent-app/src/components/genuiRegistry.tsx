import React, {createContext, useContext} from 'react';
import {Modal as NativeModal, ScrollView, StyleSheet, View, type ViewStyle} from 'react-native';
import {SafeAreaView} from 'react-native-safe-area-context';
import {defineRegistry} from '@json-render/react-native';
import {catalog} from '../model/genuiCatalog';
import {radii, spacing} from '../ui/tokens';
import {KitButton, KitCornerTag, KitDivider, KitHeader, KitIcon, KitInset, KitItem, KitPlaceholder, KitPressable, KitProgress, KitSpinner, KitStatus, KitSurface, KitTags, KitText, KitValue} from '../ui/visual';
import {Collection, MediaSurface, Metric, Overlay, Progress, RouteView, TimeDisplay, safeUrl} from './genuiWidgets';
import {ChoiceGroup, ControlledCheckbox, ControlledSwitch, ControlledText, Counter, Field, RangeEditor} from './genuiInputs';
import {AssemblyRegion, CardBodyRegions, ProgressiveImage, useRegionSkeleton} from './genuiAssembly';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {isReplyProse} from '../chat/replyProse';
import {AgentMarkdown} from '../native/Markdown';
import {useChatAppearance} from '../chat/chatTheme';
import type {Tone} from '../ui/tokens';

const align = {start: 'flex-start', center: 'center', end: 'flex-end', stretch: 'stretch'} as const;
const justify = {start: 'flex-start', center: 'center', end: 'flex-end', between: 'space-between'} as const;
type Box = {gap?: number; padding?: number; paddingX?: number; paddingY?: number; align?: keyof typeof align; justify?: keyof typeof justify; wrap?: boolean; flex?: number};
const boxStyle = (props: Box, row: boolean): ViewStyle => ({flexDirection: row ? 'row' : 'column', gap: props.gap,
  padding: props.padding, paddingHorizontal: props.paddingX, paddingVertical: props.paddingY,
  alignItems: props.align ? align[props.align] : row ? 'center' : 'stretch', justifyContent: props.justify ? justify[props.justify] : undefined,
  flexWrap: props.wrap ? 'wrap' : undefined, flex: props.flex, minWidth: props.flex != null ? 0 : undefined});
const dimension = (value: number | string | undefined): number | `${number}%` | undefined => typeof value === 'string' ? value as `${number}%` : value;

export const ChatReplySurface = createContext(false);

/**
 * A reply bubble's text tone, as every other reply's: Surface/800 on the dark chat, Content/800 on
 * the light one (its white was unreadable on the light bubble).
 */
const useReplyTone = (): Tone => useChatAppearance() === 'dark' ? 'inverseSoft' : 'secondary';

const {registry: drawingRegistry} = defineRegistry(catalog, {components: {
  Card: ({props, children}) => {
    const chatReply = useContext(ChatReplySurface), tone = useReplyTone();
    const titleWaiting = useRegionSkeleton('title', props.title), subtitleWaiting = useRegionSkeleton('subtitle', props.subtitle);
    if (chatReply) return <AssistantBubble>
      {props.title ? <KitText text={props.title} variant="body-lg-medium" tone={tone} links/> : titleWaiting ? <KitPlaceholder kind="text"/> : null}
      {props.subtitle ? <KitText text={props.subtitle} variant="body-lg" tone={tone} links/> : subtitleWaiting ? <KitPlaceholder kind="text"/> : null}
      <CardBodyRegions>{children}</CardBodyRegions>
    </AssistantBubble>;
    return <KitSurface kind="card"><View style={styles.cardBody}>
      {props.title ? <KitHeader title={props.title}/> : titleWaiting ? <KitPlaceholder kind="text"/> : null}
      {props.subtitle ? <KitText text={props.subtitle} variant="body-sm" tone="secondary"/> : subtitleWaiting ? <KitPlaceholder kind="text"/> : null}
      <CardBodyRegions>{children}</CardBodyRegions>
    </View></KitSurface>;
  },
  Column: ({props, children}) => <View style={boxStyle(props, false)}>{children}</View>,
  Row: ({props, children}) => <View style={boxStyle(props, true)}>{children}</View>,
  Spacer: ({props}) => <View style={props.flex != null ? {flex: props.flex} : {width: props.size ?? 8, height: props.size ?? 8}}/>,
  ScrollContainer: ({props, children}) => <ScrollView horizontal={props.horizontal} showsHorizontalScrollIndicator={props.showsIndicator} showsVerticalScrollIndicator={props.showsIndicator}>{children}</ScrollView>,
  SafeArea: ({children}) => <SafeAreaView>{children}</SafeAreaView>,
  Pressable: ({props, children, emit}) => <KitPressable {...props} label={props.label ?? ''} onPress={() => emit('press')} onLongPress={() => emit('longPress')}>{children}</KitPressable>,
  Text: ({props}) => {
    const chatReply = useContext(ChatReplySurface), tone = useReplyTone();
    // A text-only reply is drawn as a chat bubble; its prose is Markdown, rendered exactly as the
    // chat renders every other reply (it showed **, # and table pipes as typed). Its other lines keep
    // their style but still open their web links (#131 F03: `[label](url)` showed as typed).
    if (chatReply && isReplyProse(props)) return <AgentMarkdown text={props.text} active={false}/>;
    return <KitText {...props} {...(chatReply ? {variant: props.variant ?? 'body-lg', tone, links: true} as const : {})}/>;
  },
  Value: ({props}) => <KitValue {...props}/>,
  AppHeader: ({props}) => <KitHeader {...props}/>,
  Inset: ({props, children}) => <KitInset {...props}>{children}</KitInset>,
  Tags: ({props}) => <KitTags {...props}/>,
  CornerTag: ({props}) => <KitCornerTag {...props}/>,
  Button: ({props, emit}) => <KitButton {...props} onPress={() => emit('press')}/>,
  ItemRow: ({props, emit}) => <KitItem label={props.title} onPress={() => emit('press')}
    leading={props.leading ? <KitText text={props.leading} variant="body-md-medium"/> : undefined}
    trailing={<View style={styles.trailing}>{props.trailing && <KitText text={props.trailing} variant="body-sm" tone="secondary"/>}{props.showChevron && <KitIcon name="chevron_right" tone="secondary"/>}</View>}>
    <View style={styles.itemBody}><KitText text={props.title} variant="body-md-medium" lines={2}/>{props.subtitle && <KitText text={props.subtitle} variant="body-sm" tone="secondary"/>}</View>
  </KitItem>,
  Image: ({props}) => {
    const src = safeUrl(props.src);
    return src ? <ProgressiveImage src={src} label={props.alt} width={dimension(props.width)} height={dimension(props.height)} aspectRatio={props.aspectRatio} radius={props.radius} fit={props.fit}/> : null;
  },
  Avatar: ({props}) => {
    const size = {sm: 28, md: 40, lg: 56}[props.size ?? 'md'], src = safeUrl(props.src);
    return <View style={{width: size, height: size}}><KitInset radius={radii.full}><View style={[styles.avatar, {width: size, height: size}]}>
      {src ? <ProgressiveImage src={src} width={size} height={size} radius={radii.full}/> : <KitText text={props.initials ?? ''} variant="body-sm"/>}
    </View></KitInset></View>;
  },
  Counter: ({props, bindings}) => <Counter {...props} binding={bindings?.value}/>,
  Slider: ({props, bindings, emit}) => <RangeEditor {...props} binding={bindings?.value} emit={emit}/>,
  SearchBar: ({props, bindings, emit}) => <ControlledText {...props} search binding={bindings?.value} emit={emit}/>,
  Switch: ({props, bindings, emit}) => <ControlledSwitch {...props} binding={bindings?.checked} emit={emit}/>,
  Checkbox: ({props, bindings, emit}) => <ControlledCheckbox {...props} binding={bindings?.checked} emit={emit}/>,
  TextInput: ({props, bindings, emit}) => <ControlledText {...props} binding={bindings?.value} emit={emit}/>,
  Divider: ({props}) => <KitDivider {...props}/>,
  Spinner: ({props}) => <KitSpinner {...props}/>,
  ProgressBar: ({props}) => <KitProgress {...props}/>,
  Status: ({props}) => <KitStatus {...props}/>,
  Modal: ({props, children, emit}) => <NativeModal visible={props.visible} animationType={props.animationType ?? 'slide'} transparent onRequestClose={() => emit('close')}>
    <SafeAreaView edges={['bottom', 'left', 'right']} style={styles.modalOverlay}><View style={styles.modalContent}><KitSurface kind="sheet"><View style={styles.cardBody}>{props.title && <KitHeader title={props.title}/>}{children}</View></KitSurface></View></SafeAreaView>
  </NativeModal>,
  Metric: ({props, children, bindings}) => <Metric {...props} binding={bindings?.expanded}>{children}</Metric>,
  TimeDisplay: ({props}) => <TimeDisplay {...props}/>,
  Collection: ({props}) => <Collection {...props}/>,
  ChoiceGroup: ({props, bindings}) => <ChoiceGroup {...props} binding={bindings?.selection}/>,
  Field: ({props, bindings}) => <Field {...props} binding={bindings?.draft}/>,
  RouteView: ({props}) => <RouteView {...props}/>,
  MediaSurface: ({props}) => <MediaSurface {...props}/>,
  Overlay: ({props, children}) => <Overlay {...props}>{children}</Overlay>,
  Progress: ({props}) => <Progress {...props}/>,
}});
export const registry = {...drawingRegistry, AssemblyRegion};
const styles = StyleSheet.create({
  cardBody: {gap: spacing[12]}, itemBody: {flex: 1, minWidth: 0}, trailing: {flexDirection: 'row', alignItems: 'center', gap: spacing[4]},
  avatar: {alignItems: 'center', justifyContent: 'center'}, modalOverlay: {flex: 1, justifyContent: 'flex-end'}, modalContent: {maxHeight: '80%'},
});
