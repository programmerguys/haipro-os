/**
 * The screen workspace in the browser gallery: the switcher and a Mac's live screen on a fixture client
 * (a synthetic desktop picture, answers shaped like the task service's `screens` gateway action).
 * Sample data only; it proves layout, light and dark, and state handling, not a connected Mac.
 */
import React, {useState} from 'react';
import {ScrollView, StyleSheet, Text, useColorScheme} from 'react-native';
import {RemoteScreenView, ScreenSwitcher, workspacePalette, type ScreenClient} from '../components/RemoteScreenView';
import {workspaceText} from '../i18n/workspaces';
import {LOCAL_TARGET, parseScreenList} from '../model/screens';
import {AgentGatewayError} from '../native/agent';
import {layout, typography} from '../theme';
import {FIXTURE_DESKTOP_PNG} from './screenFixture';

const LIST = {screens: [
  {target: LOCAL_TARGET, kind: 'local', online: true, status: 'agent', width: 720, height: 1280, capabilities: ['screenshot', 'click', 'scroll', 'press']},
  {target: 'remote:mac-mini', kind: 'remote', label: 'Mac mini', online: true, status: 'online', width: 1512, height: 945,
    capabilities: ['snapshot', 'screenshot', 'click', 'type', 'press', 'scroll', 'launch']},
  {target: 'remote:macbook-air', kind: 'remote', label: 'MacBook Air', online: false, status: 'offline', error: 'REMOTE_NODE_UNREACHABLE', capabilities: []},
]};

const fixtureClient = (variant: string): ScreenClient => async operation => {
  if (variant === 'permission') throw new AgentGatewayError('permission', 'REMOTE_CALL_REJECTED:SCREEN_PERMISSION_REQUIRED');
  if (operation === 'screenshot') return {mime: 'image/png', width: 640, height: 400, data: FIXTURE_DESKTOP_PNG};
  return {ok: true};
};

/** `?screens=mac|offline|permission` (`&sample=zh` for Chinese copy): the screen workspace on its fixture. */
export function ScreenWorkspaceShot({variant, language}: {variant: string; language: 'en' | 'zh'}) {
  const dark = useColorScheme() === 'dark';
  const palette = workspacePalette(dark), t = workspaceText(language);
  const screens = parseScreenList(LIST);
  const [target, setTarget] = useState(variant === 'offline' ? 'remote:macbook-air' : 'remote:mac-mini');
  const [client] = useState(() => fixtureClient(variant));
  const remote = screens.find(screen => screen.target === target);
  return <ScrollView style={{backgroundColor: palette.page}} contentContainerStyle={styles.content}>
    <ScreenSwitcher screens={screens} selected={target} onSelect={setTarget} palette={palette} dark={dark} chinese={language === 'zh'} t={t}/>
    {remote ? <>
      <Text accessibilityRole="header" style={[typography('heading', language === 'zh'), {color: palette.ink}]}>{remote.label}</Text>
      <RemoteScreenView key={remote.target} screen={remote} language={language} palette={palette} dark={dark} refreshToken={0} t={t} client={client}/>
    </> : <Text style={[typography('body', language === 'zh'), {color: palette.secondary}]}>{t('summary')}</Text>}
  </ScrollView>;
}

const styles = StyleSheet.create({content: {padding: layout.gutter, gap: layout.gap, paddingBottom: 32}});
