// SPDX-License-Identifier: Apache-2.0
/**
 * A phone's worth of apps for the off-device shots of the live desktop: invented packages with Latin
 * and Chinese names, each with a drawn tile for an icon (a data URI, so nothing is fetched). None of
 * it is a real app's artwork.
 */
import {createMockHomeBridge, type HomeApp, type MockHomeBridge} from '../homeBridgeContract';

/** [label, package tail, tile colour, glyph] */
const CATALOG: readonly [string, string, string, string][] = [
  ['Phone', 'dialer', '#34C26B', '☎'], ['Messages', 'messaging', '#3C82F6', '✉'], ['Chrome', 'chrome', '#F2F2F2', '◎'], ['Camera', 'camera', '#2B2B2E', '◉'],
  ['Atlas Maps', 'atlas', '#5AC8A8', 'A'], ['Bloom', 'bloom', '#FF8FA3', 'B'], ['Calendar', 'calendar', '#FFFFFF', '31'], ['Clock', 'clock', '#1B1B1B', '◷'],
  ['Drift', 'drift', '#7C6CF2', 'D'], ['Ember Notes', 'embernotes', '#FF5A1F', 'E'], ['Files', 'files', '#4D9BF5', '▤'], ['Gallery', 'gallery', '#F5B841', '❖'],
  ['Harbor', 'harbor', '#1F6F8B', 'H'], ['Inkwell', 'inkwell', '#2E2A45', 'I'], ['Juno', 'juno', '#E85D75', 'J'], ['Kite Mail', 'kite', '#3AA0FF', 'K'],
  ['Lumen', 'lumen', '#F6D365', 'L'], ['Music', 'music', '#FA3C5A', '♪'], ['Nimbus Weather', 'nimbus', '#6FB1FC', 'N'], ['Orbit', 'orbit', '#111827', 'O'],
  ['Pocket Ledger', 'ledger', '#2FB380', 'P'], ['Quill', 'quill', '#8D6E63', 'Q'], ['Radar', 'radar', '#00B8A9', 'R'], ['Settings', 'settings', '#8E8E93', '⚙'],
  ['Tide', 'tide', '#3D5AFE', 'T'], ['Umbra', 'umbra', '#37474F', 'U'], ['Vesper', 'vesper', '#B388FF', 'V'], ['Wallet', 'wallet', '#1B1B1B', 'W'],
  ['Xenon', 'xenon', '#00E5FF', 'X'], ['Yarn', 'yarn', '#FFB74D', 'Y'], ['Zephyr', 'zephyr', '#80CBC4', 'Z'], ['1Pass', 'onepass', '#1A73E8', '1'],
  ['人马', 'renma', '#1B1B1B', '人'], ['微光', 'weiguang', '#07C160', '微'], ['支付口袋', 'zhifu', '#1677FF', '支'], ['淘物', 'taowu', '#FF5000', '淘'],
  ['抖动', 'doudong', '#161823', '抖'], ['地图', 'ditu', '#2ECC71', '图'], ['京选', 'jingxuan', '#E1251B', '京'], ['美食团', 'meishi', '#FFD100', '美'],
  ['小红叶', 'hongye', '#FF2442', '红'], ['飞鸽', 'feige', '#3370FF', '飞'], ['钉板', 'dingban', '#3296FA', '钉'], ['哔哔', 'bibi', '#FB7299', '哔'],
  ['网易音', 'wangyi', '#D43C33', '音'], ['知问', 'zhiwen', '#0084FF', '知'], ['豆荚', 'doujia', '#42BD56', '豆'], ['夸父', 'kuafu', '#5B6CFF', '夸'],
  ['闲集', 'xianji', '#FFE60F', '闲'], ['拼好物', 'pinhao', '#E02E24', '拼'], ['爱看', 'aikan', '#00BE06', '爱'], ['饿了吗', 'ele', '#0097FF', '饿'],
  ['欧陆词典', 'oulu', '#3F51B5', '欧'], ['日历', 'rili', '#FFFFFF', '日'], ['相册', 'xiangce', '#FF9F43', '相'], ['计算器', 'jisuan', '#424242', '＝'],
  ['录音机', 'luyin', '#EF5350', '录'], ['浏览器', 'liulan', '#29B6F6', '浏'], ['天气', 'tianqi', '#64B5F6', '天'], ['备忘录', 'beiwang', '#FFD54F', '备'],
  ['高铁出行', 'gaotie', '#1E88E5', '高'], ['哈啰骑行', 'haluo', '#00C2FF', '哈'], ['快闪', 'kuaishan', '#FF6D00', '快'], ['腾云视频', 'tengyun', '#FF7A00', '腾'],
];

const isLight = (hex: string): boolean => {
  const n = parseInt(hex.slice(1), 16);
  return ((n >> 16) & 255) * 0.299 + ((n >> 8) & 255) * 0.587 + (n & 255) * 0.114 > 186;
};

/** A drawn app tile: a soft-lit colour field with a glyph. */
function tile(colour: string, glyph: string): string {
  const inkColour = isLight(colour) ? '#1B1B1B' : '#FFFFFF';
  const size = Array.from(glyph).length > 1 ? 44 : 56;
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="126" height="126" viewBox="0 0 126 126">`
    + `<defs><linearGradient id="g" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#fff" stop-opacity=".28"/><stop offset=".55" stop-color="#fff" stop-opacity="0"/><stop offset="1" stop-color="#000" stop-opacity=".12"/></linearGradient></defs>`
    + `<rect width="126" height="126" fill="${colour}"/><rect width="126" height="126" fill="url(#g)"/>`
    + `<text x="63" y="${63 + size * 0.35}" text-anchor="middle" font-family="Helvetica, Arial, 'PingFang SC', sans-serif" font-weight="600" font-size="${size}" fill="${inkColour}">${glyph}</text></svg>`;
  // Base64, not `;utf8,`: react-native-web re-encodes inline SVG markup, which breaks markup that is already escaped.
  const bytes = encodeURIComponent(svg).replace(/%([0-9A-F]{2})/g, (_match, hex: string) => String.fromCharCode(parseInt(hex, 16)));
  return `data:image/svg+xml;base64,${btoa(bytes)}`;
}

export function shotApps(count: number = CATALOG.length): HomeApp[] {
  return CATALOG.slice(0, Math.max(0, count)).map(([labelText, tail, colour, glyph], i) => ({
    packageName: `shot.example.${tail}`, activityName: `shot.example.${tail}.Main`, label: labelText, iconUri: tile(colour, glyph), installTime: 1_700_000_000_000 + i,
  }));
}

/** The mock bridge the shot runs on: launches nothing; `Settings` and `Phone` answer as system apps. */
export function shotBridge(count: number, layout: object | null): MockHomeBridge {
  const bridge = createMockHomeBridge(shotApps(count));
  if (layout) void bridge.saveLayout(layout);
  const uninstall = bridge.requestUninstall.bind(bridge);
  bridge.requestUninstall = async packageName =>
    /\.(settings|dialer)$/.test(packageName) ? {ok: false, error: 'SYSTEM_APP'} : uninstall(packageName);
  return bridge;
}

/** Friday 11 December 2026, 09:41: the clock every shot shows. */
export const SHOT_NOW = new Date(2026, 11, 11, 9, 41, 0);
