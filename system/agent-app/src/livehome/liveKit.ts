/**
 * What any live-UI file an agent writes can import and always link on the phone: LiveHomeRoot imports this module, so
 * all of it is in the base bundle (a hot-cut file can only import modules the base has; anything else is
 * LIVE_UI_IMPORT_UNRESOLVED). Live data (`useLiveData`), real installed apps (`openApp`), the system's design tokens,
 * Home's bridge, the full-screen switch for Home's bottom edge (`setChromeHidden`), the way to Taku (`openAgent`), and
 * the layout transition the desktop uses after a hot cut.
 *
 *   import {openAgent, openApp, tokens, useLiveData} from '../livehome/liveKit';   // from src/<folder>/…
 *   const flight = useLiveData('trip.flight', {code: 'NH968', gate: '—'});
 *   <Pressable onPress={() => openApp('jp.co.ana.android.tabidachi')}>…</Pressable>
 *   <Pressable onPress={() => openAgent()}>…</Pressable>   // Taku, from anywhere on a full-screen desktop
 *
 * `useLiveData` stays importable from '../liveshell/useLiveData' too (the same module).
 */
import {home, type HomeResult} from './HomeBridge';
import * as tokens from '../liveshell/designTokens';

export {useLiveData, liveData} from '../liveshell/useLiveData';
export {tokens};
export {tone, type as homeType, motion} from './liveHomeTheme';
export {armLayoutTransition} from './HotReload';
export {home};

/** Opens an installed app (its launcher activity, or [activityName]) the way a tap on its desktop icon does. */
export function openApp(packageName: string, activityName?: string): Promise<HomeResult> {
  return home.launchApp(packageName, activityName);
}

/**
 * Full screen: `true` hides Home's bottom edge (the AI entry's glass arc and the page dots) over the live desktop page;
 * `false` (the default) brings it back. Ask on mount: after a hot cut Home shows it again unless the new code asks.
 */
export function setChromeHidden(hidden: boolean): Promise<HomeResult> {
  return home.setChromeHidden(hidden);
}

/**
 * Opens Taku, the standalone Agent (the conversation Activity, back as it was left; Home and Back return here). There
 * is no -1 page: a full-screen desktop that called `setChromeHidden(true)` puts a small button of its own on screen
 * that calls this, so the user can always reach the Agent (and ask it to change this very screen).
 */
export function openAgent(): Promise<HomeResult> {
  return home.openAgent();
}
