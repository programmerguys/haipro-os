/**
 * Which app or event source an event came from, as one closed set of icon kinds shared by the Bot
 * settings' Event Triggers and the chat's wake markers (EventSourceIcon draws them).
 *
 * Inputs are loose on purpose: a BotTrigger source (`lark`), an event bus source (`location_arrival`), an
 * ambient perception source (`mac_bridge`), the hub's display tag (`[感知·飞书]`), a binding label, or a
 * phone notification's Android package. The answer is always one of [EventSourceKind]; nothing that comes
 * in is ever shown back, so untrusted event data can pick an icon but never put text on screen.
 */

/** Apps drawn as a brand tile. */
export const BRAND_SOURCES = ['github', 'lark', 'wechat', 'wecom', 'slack', 'telegram', 'whatsapp', 'dingtalk', 'qq', 'gmail', 'imessage'] as const;
/** Event sources drawn as a line glyph. */
export const GLYPH_SOURCES = ['notification', 'calendar', 'webhook', 'delegate', 'custom', 'mail', 'sms', 'call', 'location', 'motion',
  'device', 'mac', 'ambient', 'schedule', 'memory', 'thread', 'generic'] as const;

export type BrandSource = typeof BRAND_SOURCES[number];
export type GlyphSource = typeof GLYPH_SOURCES[number];
export type EventSourceKind = BrandSource | GlyphSource;

export const isBrandSource = (kind: EventSourceKind): kind is BrandSource => (BRAND_SOURCES as readonly string[]).includes(kind);

/** Public Android package names of common apps (exact match; case-insensitive). */
const PACKAGES: Record<string, EventSourceKind> = {
  'com.tencent.mm': 'wechat',
  'com.tencent.wework': 'wecom',
  'com.ss.android.lark': 'lark', 'com.larksuite.suite': 'lark', 'com.ss.android.lark.kami': 'lark',
  'com.github.android': 'github',
  'com.slack': 'slack',
  'org.telegram.messenger': 'telegram', 'org.telegram.messenger.web': 'telegram', 'org.thunderdog.challegram': 'telegram', 'org.telegram.plus': 'telegram',
  'com.whatsapp': 'whatsapp', 'com.whatsapp.w4b': 'whatsapp',
  'com.alibaba.android.rimet': 'dingtalk',
  'com.tencent.mobileqq': 'qq', 'com.tencent.tim': 'qq', 'com.tencent.qqlite': 'qq',
  'com.google.android.gm': 'gmail',
  'com.android.email': 'mail', 'com.google.android.email': 'mail', 'com.samsung.android.email.provider': 'mail',
  'com.microsoft.office.outlook': 'mail', 'com.netease.mail': 'mail', 'com.tencent.androidqqmail': 'mail', 'com.apple.mail': 'mail',
  'com.google.android.apps.messaging': 'sms', 'com.android.mms': 'sms', 'com.samsung.android.messaging': 'sms', 'com.apple.mobilesms': 'imessage',
  'com.google.android.calendar': 'calendar', 'com.android.calendar': 'calendar', 'com.samsung.android.calendar': 'calendar',
  'com.google.android.dialer': 'call', 'com.android.dialer': 'call', 'com.samsung.android.dialer': 'call', 'com.android.incallui': 'call',
};

/** Vendor package families whose flavoured builds add a suffix. */
const PACKAGE_FAMILIES: readonly [string, EventSourceKind][] = [
  ['com.ss.android.lark.', 'lark'], ['com.larksuite.', 'lark'], ['com.tencent.wework.', 'wecom'], ['org.telegram.', 'telegram'],
];

/** Source IDs and display names (English and Chinese) the task service, the event bus and the ambient hub use. */
const ALIASES: Record<string, EventSourceKind> = {
  github: 'github', gh: 'github',
  lark: 'lark', feishu: 'lark', '飞书': 'lark',
  wechat: 'wechat', weixin: 'wechat', '微信': 'wechat',
  wecom: 'wecom', wework: 'wecom', '企业微信': 'wecom', '企微': 'wecom',
  slack: 'slack',
  telegram: 'telegram', tg: 'telegram',
  whatsapp: 'whatsapp',
  dingtalk: 'dingtalk', dingding: 'dingtalk', '钉钉': 'dingtalk',
  qq: 'qq',
  gmail: 'gmail',
  imessage: 'imessage',
  mail: 'mail', email: 'mail', 'e-mail': 'mail', '邮件': 'mail', '邮箱': 'mail',
  sms: 'sms', messages: 'sms', '短信': 'sms',
  call: 'call', phone: 'call', missed_call: 'call', '来电': 'call', '电话': 'call',
  notification: 'notification', notifications: 'notification', '通知': 'notification', '手机通知': 'notification',
  calendar: 'calendar', '日程': 'calendar', '日历': 'calendar',
  webhook: 'webhook', webhooks: 'webhook',
  delegate: 'delegate', remote_delegate: 'delegate', delegated: 'delegate', task: 'delegate', subagent: 'delegate',
  '委派': 'delegate', '任务': 'delegate', '任务完成': 'delegate',
  custom: 'custom', '自定义': 'custom',
  location: 'location', location_arrival: 'location', arrival: 'location', '位置': 'location', '位置到达': 'location',
  motion: 'motion', driving: 'motion', '运动': 'motion',
  device: 'device', battery: 'device', network: 'device', screenshot: 'device', download: 'device',
  '设备': 'device', '电量': 'device', '网络': 'device',
  mac_bridge: 'mac', mac: 'mac',
  ambient: 'ambient', perception: 'ambient', '感知': 'ambient',
  cron: 'schedule', timer: 'schedule', schedule: 'schedule', pulse: 'schedule', heartbeat: 'schedule',
  '定时': 'schedule', '定时任务': 'schedule', '定时等待': 'schedule', '心跳': 'schedule',
  memory_nudge: 'memory', memory: 'memory',
  thread: 'thread', '对话事件': 'thread',
};

/** Brand words searched inside a free-form label, most specific first (企业微信 before 微信). */
const KEYWORDS: readonly [RegExp, EventSourceKind][] = [
  [/企业微信|企微|\bwecom\b|\bwework\b/i, 'wecom'],
  [/微信|\bwechat\b|\bweixin\b/i, 'wechat'],
  [/飞书|\blark\b|\bfeishu\b/i, 'lark'],
  [/\bgithub\b/i, 'github'],
  [/钉钉|\bdingtalk\b/i, 'dingtalk'],
  [/\bslack\b/i, 'slack'],
  [/\btelegram\b/i, 'telegram'],
  [/\bwhatsapp\b/i, 'whatsapp'],
  [/\bgmail\b/i, 'gmail'],
  [/\bimessage\b/i, 'imessage'],
  [/\bqq\b/i, 'qq'],
];

/** The hub's display tag, `[感知·微信]`, with half- or full-width brackets and separators. */
const PERCEPTION_TAG = /[[【]?\s*感知\s*[·・:：.\-]\s*([^\]】\s·]{1,12})\s*[\]】]?/;

const norm = (value: unknown): string => typeof value === 'string' ? value.trim().toLowerCase() : '';

/** The app an Android package belongs to, or null for a package this table does not know. */
export function packageSource(appPackage: unknown): EventSourceKind | null {
  const pkg = norm(appPackage);
  if (!pkg) return null;
  if (PACKAGES[pkg]) return PACKAGES[pkg];
  // Flavoured builds keep their vendor prefix: com.ss.android.lark.xx, com.tencent.mm.xx.
  for (const [prefix, kind] of PACKAGE_FAMILIES) if (pkg.startsWith(prefix)) return kind;
  return null;
}

/** A source ID or display name, exactly (`lark`, `remote_delegate`, `飞书`, `Mac`), or null. */
export function aliasSource(value: unknown): EventSourceKind | null {
  const key = norm(value);
  return key ? ALIASES[key] ?? null : null;
}

/** The source inside a perception tag (`[感知·飞书]` → lark), or null without one. */
export function tagSource(text: unknown): EventSourceKind | null {
  if (typeof text !== 'string') return null;
  const match = PERCEPTION_TAG.exec(text);
  return match ? aliasSource(match[1]) ?? 'ambient' : null;
}

/** The first brand named anywhere in [text], or null. */
export function keywordSource(text: unknown): EventSourceKind | null {
  if (typeof text !== 'string' || !text) return null;
  for (const [pattern, kind] of KEYWORDS) if (pattern.test(text)) return kind;
  return null;
}

export interface EventSourceHint {
  /** A source ID or display name: BotTrigger, bus, ambient. */
  source?: string | null;
  /** The phone notification's package, when there is one. */
  appPackage?: string | null;
  /** A binding label, a perception tag, or other short display text naming where the event came from. */
  label?: string | null;
}

/** Sources too general to beat a brand the label names. */
const OPEN_ENDED: ReadonlySet<EventSourceKind> = new Set(['notification', 'ambient', 'custom', 'generic']);

/**
 * The icon kind for one event. In order: a known app package (a `wechat` trigger fired by WeCom shows
 * WeCom), a perception tag in the label, the source itself, and, while that is still only a general
 * source, a brand named in the label. Anything else is `generic`.
 */
export function resolveEventSource(hint: EventSourceHint | string | null | undefined): EventSourceKind {
  const {source, appPackage, label} = typeof hint === 'string' ? {source: hint} as EventSourceHint : hint ?? {};
  const fromPackage = packageSource(appPackage);
  if (fromPackage) return fromPackage;
  const tagged = tagSource(label) ?? tagSource(source);
  if (tagged && tagged !== 'ambient') return tagged;
  const own = aliasSource(source) ?? tagged ?? keywordSource(source) ?? 'generic';
  if (!OPEN_ENDED.has(own)) return own;
  return keywordSource(label) ?? (own === 'generic' && appPackage ? 'notification' : own);
}

const NAMES: Record<EventSourceKind, [en: string, zh: string]> = {
  github: ['GitHub', 'GitHub'], lark: ['Lark', '飞书'], wechat: ['WeChat', '微信'], wecom: ['WeCom', '企业微信'], slack: ['Slack', 'Slack'],
  telegram: ['Telegram', 'Telegram'], whatsapp: ['WhatsApp', 'WhatsApp'], dingtalk: ['DingTalk', '钉钉'], qq: ['QQ', 'QQ'],
  gmail: ['Gmail', 'Gmail'], imessage: ['iMessage', 'iMessage'], notification: ['Notification', '通知'], calendar: ['Calendar', '日程'],
  webhook: ['Webhook', 'Webhook'], delegate: ['Delegated work', '委派任务'], custom: ['Custom rule', '自定义规则'], mail: ['Mail', '邮件'],
  sms: ['SMS', '短信'], call: ['Call', '来电'], location: ['Location', '位置'], motion: ['Motion', '运动'], device: ['Device', '设备'],
  mac: ['Mac', 'Mac'], ambient: ['Perception', '感知'], schedule: ['Schedule', '定时'], memory: ['Memory', 'Memory'],
  thread: ['Conversation', '对话'], generic: ['Event', '事件'],
};

/** A short display name for [kind], from this table only. */
export const eventSourceName = (kind: EventSourceKind, language: 'en' | 'zh'): string => NAMES[kind][language === 'zh' ? 1 : 0];

/** What a wake marker knows about its source: the binding or trigger, its label, and the first event's own source and package. */
export function wakeSourceHint(frame: {source: string; label: string; eventSource?: string; appPackage?: string}): EventSourceHint {
  return {source: frame.eventSource || frame.source, label: frame.label, ...(frame.appPackage ? {appPackage: frame.appPackage} : {})};
}

/**
 * What one event-bus record says about where it came from: a notification's package (its payload, else its
 * match key), an ambient event's perception tag and own source.
 */
export function eventRecordHint(event: {source: string; matchKey: string; payload?: unknown} | undefined, fallback: string): EventSourceHint {
  if (!event) return {source: fallback};
  const payload = event.payload && typeof event.payload === 'object' ? event.payload as Record<string, unknown> : {};
  const pick = (value: unknown) => typeof value === 'string' ? value.slice(0, 120) : '';
  const appPackage = pick(payload.packageName) || pick(payload.appPackage) || pick(payload.sourcePackage)
    || (event.source === 'notification' && /^[A-Za-z][\w]*(\.[A-Za-z0-9_]+)+$/.test(event.matchKey) ? event.matchKey : '');
  const own = pick(payload.source);
  return {source: own && aliasSource(own) ? own : event.source, label: pick(payload.tag), ...(appPackage ? {appPackage} : {})};
}
