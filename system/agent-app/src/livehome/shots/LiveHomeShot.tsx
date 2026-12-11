// SPDX-License-Identifier: Apache-2.0
/**
 * The live desktop on the web, for looking at it without a phone: the real `LiveHomeDesktop` on the
 * mock bridge (./fixtures), in a 412 × 917 dp frame over a stand-in wallpaper. Nothing routes here in
 * the app; to open it, add a one-line route locally and remove it again:
 *
 *   printf "export {default} from '../livehome/shots/LiveHomeShot';\n" > src/app/livehome-shot.tsx
 *   npx expo start --web --localhost --port 8097
 *   /livehome-shot?mode=2d|3d&lang=zh|en&count=64&wall=canvas|soft|dusk&focus=<package tail>&strip=0|1&w=412&h=917
 *
 * What the page does not draw is drawn here as stand-ins: the wallpaper (Home's, behind the pager) and
 * the AI entry strip (Home's, over the bottom 174 dp). The browser has no native animation driver and
 * keeps one camera per laid-out view, so motion and the 3D turn are close to the phone's, not equal.
 */
import React, {useEffect, useState} from 'react';
import {ActivityIndicator, StyleSheet, View} from 'react-native';
import {useTakuFonts} from '../../theme/useTakuFonts';
import {LiveHomeDesktop} from '../LiveHomeRoot';
import {SHOT_NOW, shotBridge} from './fixtures';

/** A Pixel 9's page: 412 × 917 dp, content from y = 65, Home's AI entry strip over the last 174 dp. */
export const SHOT_FRAME = {width: 412, height: 917, topInset: 65, bottomInset: 174} as const;

const param = (name: string): string | null => typeof window === 'undefined' ? null : new URLSearchParams(window.location.search).get(name);

const FAMILIES = ['TakuBody', 'TakuBodyMedium', 'TakuDisplay', 'TakuChinese', 'TakuChineseMedium', 'TakuCode'];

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

const WALLS: Record<string, object> = {
  // The design system's canvas, flat: what Home shows with no wallpaper set.
  canvas: {backgroundColor: '#E3E3E3'},
  // A light wallpaper in the design system's soft accents.
  soft: {backgroundColor: '#E9E7E2', backgroundImage: 'radial-gradient(circle at 18% 12%, #F6D9C6 0%, rgba(246,217,198,0) 46%), radial-gradient(circle at 88% 30%, #D9E4D2 0%, rgba(217,228,210,0) 44%), radial-gradient(circle at 60% 92%, #DCD6EE 0%, rgba(220,214,238,0) 52%)'},
  // A mid-tone wallpaper, to see what ink text and white glass do when the wall is not light.
  dusk: {backgroundColor: '#8C8FA6', backgroundImage: 'linear-gradient(160deg, #C9B8C4 0%, #8C8FA6 46%, #5D6B8A 100%)'},
};

const now = () => SHOT_NOW;

export default function LiveHomeShot() {
  const [fonts] = useTakuFonts();
  const faces = useEveryFace(fonts);
  const mode = param('mode') === '3d' ? '3d' : '2d';
  const language = param('lang') === 'en' ? 'en' : 'zh';
  const count = Number(param('count') ?? 64);
  const focus = param('focus');
  const [bridge] = useState(() => shotBridge(Number.isFinite(count) ? count : 64, {
    version: 1, mode, order: [], ...(focus ? {focus: `shot.example.${focus}/shot.example.${focus}.Main`} : {}),
  }));
  // What the page asked of Home, for a script driving the shot: `window.liveHomeCalls`.
  useEffect(() => { (globalThis as {liveHomeCalls?: string[]}).liveHomeCalls = bridge.calls; }, [bridge]);
  if (!fonts || !faces) return <View style={styles.loading}><ActivityIndicator/></View>;
  return <View style={styles.stage}>
    <View testID="live-home-shot" style={[styles.frame, {width: Number(param('w')) || SHOT_FRAME.width, height: Number(param('h')) || SHOT_FRAME.height}, WALLS[param('wall') ?? 'soft'] ?? WALLS.soft]}>
      <LiveHomeDesktop bridge={bridge} language={language} hour24 now={now} topInset={SHOT_FRAME.topInset} bottomInset={SHOT_FRAME.bottomInset}/>
      {param('strip') === '0' ? null : <View style={styles.strip} pointerEvents="none">
        <View style={styles.entry}><View style={styles.sphere}/></View>
        <View style={styles.dots}><View style={styles.dot}/><View style={[styles.dot, styles.dotOn]}/><View style={styles.dot}/></View>
      </View>}
    </View>
  </View>;
}

const styles = StyleSheet.create({
  stage: {flex: 1, alignItems: 'flex-start', backgroundColor: '#FFFFFF'},
  frame: {width: SHOT_FRAME.width, height: SHOT_FRAME.height, overflow: 'hidden'},
  loading: {flex: 1, alignItems: 'center', justifyContent: 'center'},
  // Stand-in for Home's AI entry: a glass bar, the sphere, the page dots. Not this page's drawing.
  strip: {position: 'absolute', left: 0, right: 0, bottom: 0, height: SHOT_FRAME.bottomInset, alignItems: 'center', justifyContent: 'flex-end', paddingBottom: 30},
  entry: {width: '92%', height: 64, borderRadius: 32, alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.5)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.7)', backdropFilter: 'blur(16px)'} as object,
  sphere: {width: 40, height: 40, borderRadius: 20, backgroundColor: '#1B1B1B'},
  dots: {flexDirection: 'row', gap: 6, marginTop: 14},
  dot: {width: 5, height: 5, borderRadius: 3, backgroundColor: 'rgba(27,27,27,0.24)'},
  dotOn: {backgroundColor: 'rgba(27,27,27,0.8)'},
});
