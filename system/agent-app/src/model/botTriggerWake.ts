/**
 * The turn a Bot's event trigger starts in the Bot's own conversation (BotEventTriggerRouter.render on the
 * phone's task service). Nobody typed it, and its body is the events themselves inside a fenced block, so the
 * chat shows it as the same quiet wake marker as an event-bus wake instead of a bubble on the owner's side.
 *
 * Only the fixed frame is read: the marker line, the `Matched trigger <id> (<source>)` lines, the event count,
 * and, from the fenced JSON lines, the `source`/`eventSource`/`appPackage` fields that pick the icon. Event text
 * (titles, senders, bodies) is never taken, so nothing from outside reaches the screen through this path.
 */
import type {WakeFrame} from './proactiveEvents.ts';

const HEAD = /^\[HaiPro bot trigger ([0-9a-f]{8,64})\] Event-triggered wake: not a message from the owner\.\n/;
const MATCHED = /^Matched trigger ([A-Za-z0-9_-]{1,64}) \(([a-z][a-z0-9_]{0,31})\)$/gm;
const COUNT = /^Events \((\d{1,3}), oldest first/m;
const FENCE = /^<<<EVENT_DATA ([0-9a-f]{8,64})>>>\n([\s\S]*?)\n?<<<END_EVENT_DATA \1>>>$/m;
const TOKEN = /^[A-Za-z0-9_.-]{1,120}$/;

const token = (value: unknown): string => typeof value === 'string' && TOKEN.test(value) ? value : '';

/** The marker frame of a Bot trigger wake, or null for any other text. */
export function parseBotTriggerWake(value: string): WakeFrame | null {
  const head = HEAD.exec(value);
  if (!head) return null;
  const matched = [...value.matchAll(MATCHED)];
  let eventSource = '', appPackage = '', firstSource = '', lines = 0;
  const body = FENCE.exec(value)?.[2] ?? '';
  for (const line of body.split('\n')) {
    if (!line.startsWith('{')) continue;
    lines++;
    if (lines > 1) continue;
    try {
      const row = JSON.parse(line) as Record<string, unknown>;
      firstSource = token(row.source);
      eventSource = token(row.eventSource);
      appPackage = token(row.appPackage);
    } catch { /* A clipped line: the frame alone still names the trigger. */ }
  }
  const source = matched[0]?.[2] ?? firstSource;
  if (!source) return null;
  const count = Number(COUNT.exec(value)?.[1] ?? lines) || 1;
  return {bindingId: matched[0]?.[1] ?? `bot_${head[1].slice(0, 8)}`, label: '', source, matchKey: '*', cadence: 'immediate', events: count,
    wait: 'none', origin: 'bot', ...(eventSource ? {eventSource} : {}), ...(appPackage ? {appPackage} : {})};
}
