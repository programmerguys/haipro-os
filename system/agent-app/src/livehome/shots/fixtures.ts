// SPDX-License-Identifier: Apache-2.0
/**
 * A phone's worth of apps for the off-device shots of the live desktop. The system apps carry the
 * package names a Taku image ships, so the page draws and orders them as it would on the phone; the
 * rest are invented, with Latin and Chinese names. Every icon is a drawn tile (a data URI, so nothing
 * is fetched by the page); none of it is a real app's artwork.
 */
import {createMockHomeBridge, type HomeApp, type MockHomeBridge} from '../homeBridgeContract';

/** [label, package, glyph asset]: apps the stock desktop draws as a dark glyph. */
const GLYPH_APPS: readonly [string, string, string][] = [
  ['Phone', 'com.android.dialer', 'phone'], ['Browser', 'org.lineageos.jelly', 'browser'], ['Messaging', 'com.android.messaging', 'message'],
  ['Camera', 'org.lineageos.aperture', 'camera'], ['Calculator', 'com.android.calculator2', 'calculator'], ['Clock', 'com.android.deskclock', 'clock'],
  ['Contacts', 'com.android.contacts', 'contacts'], ['Files', 'com.android.documentsui', 'files'], ['Settings', 'com.android.settings', 'settings'],
];
/** The glyphs drawn on a 48-unit viewport; the others use 32 (AppCatalog.renderAsset). */
const CORE_GLYPHS = ['phone', 'browser', 'message', 'camera'];

/** [label, package]: shipped Taku apps, which the stock desktop gathers into one folder. */
const TAKU_APPS: readonly [string, string][] = [['Taku Memory', 'org.agentos.memory'], ['Taku Proactivity', 'org.agentos.proactivity'], ['Taku Surfaces', 'org.agentos.surfaces']];

/** [label, package tail, tile colour, mark]: invented apps with their own colourful icons. */
const OTHER_APPS: readonly [string, string, string, string][] = [
  ['Atlas Maps', 'atlas', '#5AC8A8', 'A'], ['Bloom', 'bloom', '#FF8FA3', 'B'], ['Calendar', 'calendar', '#FFFFFF', '31'], ['Drift', 'drift', '#7C6CF2', 'D'],
  ['Ember Notes', 'embernotes', '#FF5A1F', 'E'], ['Gallery', 'gallery', '#F5B841', '❖'], ['Harbor', 'harbor', '#1F6F8B', 'H'], ['Inkwell', 'inkwell', '#2E2A45', 'I'],
  ['Juno', 'juno', '#E85D75', 'J'], ['Kite Mail', 'kite', '#3AA0FF', 'K'], ['Lumen', 'lumen', '#F6D365', 'L'], ['Music', 'music', '#FA3C5A', '♪'],
  ['Nimbus Weather Forecast', 'nimbus', '#6FB1FC', 'N'], ['Orbit', 'orbit', '#111827', 'O'], ['Pocket Ledger', 'ledger', '#2FB380', 'P'], ['Quill', 'quill', '#8D6E63', 'Q'],
  ['Radar', 'radar', '#00B8A9', 'R'], ['Tide', 'tide', '#3D5AFE', 'T'], ['Umbra', 'umbra', '#37474F', 'U'], ['Vesper', 'vesper', '#B388FF', 'V'],
  ['Wallet', 'wallet', '#1B1B1B', 'W'], ['Xenon', 'xenon', '#00E5FF', 'X'], ['Yarn', 'yarn', '#FFB74D', 'Y'], ['Zephyr', 'zephyr', '#80CBC4', 'Z'],
  ['人马', 'renma', '#1B1B1B', '人'], ['微光', 'weiguang', '#07C160', '微'], ['支付口袋', 'zhifu', '#1677FF', '支'], ['淘物', 'taowu', '#FF5000', '淘'],
  ['地图', 'ditu', '#2ECC71', '图'], ['京选', 'jingxuan', '#E1251B', '京'], ['美食团', 'meishi', '#FFD100', '美'], ['小红叶', 'hongye', '#FF2442', '红'],
  ['飞鸽', 'feige', '#3370FF', '飞'], ['哔哔', 'bibi', '#FB7299', '哔'], ['知问', 'zhiwen', '#0084FF', '知'], ['高铁出行管家', 'gaotie', '#1E88E5', '高'],
];

const isLight = (hex: string): boolean => {
  const n = parseInt(hex.slice(1), 16);
  return ((n >> 16) & 255) * 0.299 + ((n >> 8) & 255) * 0.587 + (n & 255) * 0.114 > 186;
};

// Base64, not `;utf8,`: react-native-web re-encodes inline SVG markup, which breaks markup that is already escaped.
const dataUri = (svg: string): string =>
  `data:image/svg+xml;base64,${btoa(encodeURIComponent(svg).replace(/%([0-9A-F]{2})/g, (_match, hex: string) => String.fromCharCode(parseInt(hex, 16))))}`;

/** A full-bleed app tile: a soft-lit colour field with a mark, square like an adaptive icon without its mask. */
function tile(colour: string, mark: string): string {
  const inkColour = isLight(colour) ? '#1B1B1B' : '#FFFFFF';
  const size = Array.from(mark).length > 1 ? 44 : 56;
  return dataUri(`<svg xmlns="http://www.w3.org/2000/svg" width="126" height="126" viewBox="0 0 126 126">`
    + `<defs><linearGradient id="g" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#fff" stop-opacity=".28"/><stop offset=".55" stop-color="#fff" stop-opacity="0"/><stop offset="1" stop-color="#000" stop-opacity=".12"/></linearGradient></defs>`
    + `<rect width="126" height="126" fill="${colour}"/><rect width="126" height="126" fill="url(#g)"/>`
    + `<text x="63" y="${63 + size * 0.35}" text-anchor="middle" font-family="Helvetica, Arial, 'PingFang SC', sans-serif" font-weight="600" font-size="${size}" fill="${inkColour}">${mark}</text></svg>`);
}

/**
 * A glyph icon as Home hands it over: #1B1B1B on nothing, the asset centred on its viewport. With the
 * asset's own SVG (see LiveHomeShot's `assets`) it is that drawing; without, a plain letter stands in.
 */
function glyphTile(asset: string, label: string, markup: string | undefined): string {
  const viewport = CORE_GLYPHS.includes(asset) ? 48 : 32;
  if (!markup) {
    return dataUri(`<svg xmlns="http://www.w3.org/2000/svg" width="126" height="126" viewBox="0 0 48 48">`
      + `<text x="24" y="34" text-anchor="middle" font-family="Helvetica, Arial, sans-serif" font-weight="700" font-size="28" fill="#1B1B1B">${label[0]}</text></svg>`);
  }
  const source = Number(/\swidth="([\d.]+)"/.exec(markup)?.[1] ?? viewport);
  const inset = (viewport - source) / 2;
  const nested = markup.replace('<svg', `<svg x="${inset}" y="${inset}"`);
  return dataUri(`<svg xmlns="http://www.w3.org/2000/svg" width="126" height="126" viewBox="0 0 ${viewport} ${viewport}"><g fill="#1B1B1B">${nested}</g></svg>`);
}

/**
 * The apps, in the order Home lists them (by name). `glyphs` is the SVG markup of Home's launcher
 * assets by name, when the shot was given them.
 */
export function shotApps(count: number = Infinity, glyphs: Readonly<Record<string, string>> = {}): HomeApp[] {
  const app = (label: string, packageName: string, iconUri: string): HomeApp => ({packageName, activityName: `${packageName}.Main`, label, iconUri, installTime: 1_700_000_000_000});
  const all = [
    ...GLYPH_APPS.map(([label, packageName, asset]) => app(label, packageName, glyphTile(asset, label, glyphs[asset]))),
    ...TAKU_APPS.map(([label, packageName]) => app(label, packageName, tile('#1B1B1B', '◐'))),
    ...OTHER_APPS.map(([label, tail, colour, mark]) => app(label, `shot.example.${tail}`, tile(colour, mark))),
  ];
  return all.slice(0, Math.max(0, count)).sort((a, b) => a.label.localeCompare(b.label, 'en'));
}

/** The glyph assets the fixtures can use, by name. */
export const SHOT_GLYPHS: readonly string[] = [...new Set(GLYPH_APPS.map(([, , asset]) => asset))];

/** The mock bridge the shot runs on: launches nothing; the glyph apps answer as system apps. */
export function shotBridge(apps: readonly HomeApp[]): MockHomeBridge {
  const bridge = createMockHomeBridge(apps);
  const system = new Set(GLYPH_APPS.map(([, packageName]) => packageName));
  const uninstall = bridge.requestUninstall.bind(bridge);
  bridge.requestUninstall = async packageName => (system.has(packageName) ? {ok: false, error: 'SYSTEM_APP'} : uninstall(packageName));
  return bridge;
}
