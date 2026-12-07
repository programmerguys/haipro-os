import React, {useEffect, useState} from 'react';
import {ActivityIndicator, Platform, StyleSheet, Text, View} from 'react-native';
import {Redirect} from 'expo-router';
import ComponentGallery from '../gallery/ComponentGallery';
import {FeedShot} from '../gallery/FeedGallery';
import {AppPermissionsScreen} from '../components/AppPermissionsScreen';
import {isPermissionMode} from '../model/appPermissions';
import {createFixturePermissionsRepository, FIXTURE_NOW} from '../model/appPermissionsFixture';
import {ProactiveChatShot, ProactivePanelShot} from '../gallery/ProactiveShots';
import {ScreenWorkspaceShot} from '../gallery/ScreenShots';
import {AvatarShot} from '../gallery/AvatarShots';
import {TaskShot} from '../gallery/TaskShots';
import {ProjectShot} from '../gallery/ProjectShots';
import {DelegationShot} from '../gallery/DelegationShots';
import {TimestampShot} from '../gallery/TimestampShots';
import {languageFor} from '../i18n';
import {colors, typography} from '../theme';
import {useTakuFonts} from '../theme/useTakuFonts';

export default function ComponentsPage() {
  const [fonts, fontError] = useTakuFonts();
  const [assetBase] = useState(() => Platform.OS === 'web' ? window.location.origin : '');
  useEffect(() => {
    if (Platform.OS === 'web') document.title = 'Taku · Component catalog';
  }, []);
  if (Platform.OS !== 'web') return <Redirect href="/"/>;
  if (fontError) return <View style={styles.loading}><Text style={typography('body', true)}>Component fonts failed to load: {fontError.message}</Text></View>;
  if (!fonts || !assetBase) return <View style={styles.loading}><ActivityIndicator color={colors.ink}/><Text style={typography('body', true)}>Loading component catalog…</Text></View>;
  const params = new URLSearchParams(window.location.search);
  const feedShot = params.get('feed');
  if (feedShot) return <FeedShot assetBase={assetBase} cardId={feedShot}/>;
  const permissions = params.get('permissions');
  if (permissions !== null) return <PermissionsShot mode={permissions}/>;
  // `?proactive=panel|empty|error|<source>|chat` (`&sample=zh` for Chinese sample content): Proactivity on its sample bus.
  const proactive = params.get('proactive');
  if (proactive !== null) {
    const sample = params.get('sample') === 'zh' ? 'zh' : 'en';
    return proactive === 'chat' ? <ProactiveChatShot language={sample} interface={languageFor(navigator.language)}/>
      : <ProactivePanelShot variant={/^[a-z][a-z0-9_.-]{1,63}$/.test(proactive) ? proactive : 'panel'} language={sample}/>;
  }
  // `?screens=mac|offline|permission` (`&sample=zh`): the screen workspace (switcher and a Mac's live screen) on its fixture.
  const screens = params.get('screens');
  if (screens !== null) return <ScreenWorkspaceShot variant={screens} language={params.get('sample') === 'zh' ? 'zh' : 'en'}/>;
  // `?tasks=all` (`&sample=zh`, `&theme=light`): the computer legend, a Task turn live and folded, a computer's Task page.
  const tasks = params.get('tasks');
  if (tasks !== null) return <TaskShot language={params.get('sample') === 'zh' ? 'zh' : 'en'} theme={params.get('theme') === 'light' ? 'light' : 'dark'}/>;
  // `?projects=all` (`&sample=zh`, `&theme=light`): the v2.0 workspace sidebar, the Task strip and the Task run sheet.
  const projects = params.get('projects');
  if (projects !== null) return <ProjectShot language={params.get('sample') === 'zh' ? 'zh' : 'en'} theme={params.get('theme') === 'light' ? 'light' : 'dark'}/>;
  // `?delegations=all` (`&sample=zh`, `&theme=light`): standalone delegation cards in the timeline and their catalogue.
  const delegations = params.get('delegations');
  if (delegations !== null) return <DelegationShot language={params.get('sample') === 'zh' ? 'zh' : 'en'} theme={params.get('theme') === 'light' ? 'light' : 'dark'}/>;
  // `?timestamps=all` (`&sample=zh`, `&theme=light`): the chat's iMessage-style time lines and slide-to-reveal minutes.
  const timestamps = params.get('timestamps');
  if (timestamps !== null) return <TimestampShot language={params.get('sample') === 'zh' ? 'zh' : 'en'} theme={params.get('theme') === 'light' ? 'light' : 'dark'}/>;
  // `?avatar=all|<expression>` (`&lang=zh`): Taku Bot's expressions with their first-person lines.
  const avatar = params.get('avatar');
  if (avatar !== null) return <AvatarShot expression={avatar} language={params.get('lang') === 'zh' ? 'zh' : 'en'}/>;
  return <ComponentGallery assetBase={assetBase}/>;
}

/** `?permissions=deny|manual|auto|yolo`: the App permissions screen on the deterministic fixture (never on-device). */
function PermissionsShot({mode}: {mode: string}) {
  const [repository] = useState(() => createFixturePermissionsRepository({mode: isPermissionMode(mode) ? mode : 'deny'}));
  return <AppPermissionsScreen repository={repository} pollMs={0} now={() => FIXTURE_NOW}/>;
}

const styles = StyleSheet.create({loading: {flex: 1, alignItems: 'center', justifyContent: 'center', gap: 16, backgroundColor: colors.page}});
