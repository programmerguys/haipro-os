// SPDX-License-Identifier: Apache-2.0
/**
 * The live desktop on the web, for looking at it without a phone: the real `LiveHomeDesktop` on the
 * mock bridge (./fixtures), in a phone-sized frame. Nothing routes here in the app; to open it, add a
 * one-line route locally and remove it again:
 *
 *   printf "export {default} from '../livehome/shots/LiveHomeShot';\n" > src/app/livehome-shot.tsx
 *   npx expo start --web --localhost --port 8097
 *   /livehome-shot?lang=en|zh&count=48&w=412&h=924&status=66&nav=24&wall=<image url>&assets=<url of Home's launcher SVGs>
 *
 * What the page does not draw is drawn here as stand-ins: the wallpaper (Home's, behind the pager) and
 * Home's AI entry strip with the page dots. To compare with the phone, copy Home's own files into
 * `public/` first and point `wall` and `assets` at them
 * (modules/taku-home/android/src/main/assets/feed/home/wallpaper.jpg and …/assets/launcher/*.svg).
 */
import React, {useEffect, useState} from 'react';
import {ActivityIndicator, StyleSheet, View} from 'react-native';
import {useTakuFonts} from '../../theme/useTakuFonts';
import type {MockHomeBridge} from '../homeBridgeContract';
import {LiveHomeDesktop} from '../LiveHomeRoot';
import {SHOT_GLYPHS, shotApps, shotBridge} from './fixtures';

/** A Pixel 9's page in dp, with its 66 dp status bar and 24 dp navigation bar. */
export const SHOT_FRAME = {width: 412, height: 924, status: 66, nav: 24} as const;

const param = (name: string): string | null => typeof window === 'undefined' ? null : new URLSearchParams(window.location.search).get(name);
const numberParam = (name: string, fallback: number): number => {
  const value = Number(param(name) ?? NaN);
  return Number.isFinite(value) && value > 0 ? value : fallback;
};

const FAMILIES = ['TakuBody', 'TakuDisplay'];

/** A browser fetches a face only when a glyph needs it; ask for every face first so nothing is measured in a fallback. */
function useEveryFace(ready: boolean): boolean {
  const [loaded, setLoaded] = useState(false);
  useEffect(() => {
    if (!ready || typeof document === 'undefined' || !document.fonts) return;
    let current = true;
    void Promise.all(FAMILIES.map(family => document.fonts.load(`16px ${family}`).catch(() => null))).then(() => { if (current) setLoaded(true); });
    return () => { current = false; };
  }, [ready]);
  return loaded;
}

/** Home's launcher glyphs by name, fetched from `base` (nothing when it is not given or a file is missing). */
async function fetchGlyphs(base: string | null): Promise<Record<string, string>> {
  if (!base) return {};
  const found = await Promise.all(SHOT_GLYPHS.map(async name => {
    try {
      const response = await fetch(`${base.replace(/\/$/, '')}/${name}.svg`);
      const markup = response.ok ? await response.text() : '';
      return [name, markup.includes('<svg') ? markup : ''] as const;
    } catch { return [name, ''] as const; }
  }));
  return Object.fromEntries(found.filter(([, markup]) => markup));
}

export default function LiveHomeShot() {
  const [fonts] = useTakuFonts();
  const faces = useEveryFace(fonts);
  const language = param('lang') === 'zh' ? 'zh' : 'en';
  const width = numberParam('w', SHOT_FRAME.width), height = numberParam('h', SHOT_FRAME.height);
  const status = numberParam('status', SHOT_FRAME.status), nav = Number(param('nav') ?? SHOT_FRAME.nav) || 0;
  const wall = param('wall');
  const [bridge, setBridge] = useState<MockHomeBridge | null>(null);
  useEffect(() => {
    let current = true;
    void fetchGlyphs(param('assets')).then(glyphs => {
      if (!current) return;
      const next = shotBridge(shotApps(numberParam('count', Infinity), glyphs));
      // What the page asked of Home, for a script driving the shot: `window.liveHomeCalls`.
      (globalThis as {liveHomeCalls?: string[]}).liveHomeCalls = next.calls;
      setBridge(next);
    });
    return () => { current = false; };
  }, []);
  if (!fonts || !faces || !bridge) return <View style={styles.loading}><ActivityIndicator/></View>;
  // The insets Home hands the page (HomeScreen.kt): status bar (52 at least) + 13 above, 150 + navigation bar below.
  const topInset = Math.max(status, 52) + 13, bottomInset = 150 + nav;
  return <View style={styles.stage}>
    <View testID="live-home-shot" style={[styles.frame, {width, height}, wall ? ({backgroundImage: `url(${wall})`, backgroundSize: 'cover', backgroundPosition: 'center'} as object) : null]}>
      <LiveHomeDesktop bridge={bridge} language={language} topInset={topInset} bottomInset={bottomInset}/>
      {param('strip') === '0' ? null : <View style={styles.strip} pointerEvents="none">
        <View style={[styles.sphere, {width: width * 480 / 412, left: width / 2 - width * 240 / 412}]}/>
        <View style={[styles.dots, {bottom: nav + 8}]}><View style={styles.dot}/><View style={[styles.dot, styles.dotOn]}/><View style={styles.dot}/><View style={styles.dot}/></View>
        {nav > 0 ? <View style={styles.handle}/> : null}
      </View>}
    </View>
  </View>;
}

const styles = StyleSheet.create({
  stage: {flex: 1, alignItems: 'flex-start', backgroundColor: '#FFFFFF'},
  // The design system's canvas: what Home shows with no wallpaper.
  frame: {overflow: 'hidden', backgroundColor: '#E3E3E3'},
  loading: {flex: 1, alignItems: 'center', justifyContent: 'center'},
  // Stand-ins for Home's AI entry (AssistantEntry.kt): the glass sphere's cap, 70 dp of it above the
  // bottom edge, and the page dots 8 dp above the navigation bar. Not this page's drawing.
  strip: {position: 'absolute', left: 0, right: 0, bottom: 0, height: 118, overflow: 'hidden'},
  sphere: {position: 'absolute', top: 48, height: 157, borderRadius: '50%', backgroundColor: 'rgba(240,242,246,0.72)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.9)', backdropFilter: 'blur(12px)'} as object,
  dots: {position: 'absolute', left: 0, right: 0, flexDirection: 'row', justifyContent: 'center', alignItems: 'center', gap: 8},
  dot: {width: 6, height: 6, borderRadius: 3, backgroundColor: 'rgba(0,0,0,0.08)'},
  dotOn: {width: 12, backgroundColor: '#1B1B1B'},
  handle: {position: 'absolute', alignSelf: 'center', bottom: 10, width: 108, height: 3, borderRadius: 2, backgroundColor: '#1B1B1B'},
});
