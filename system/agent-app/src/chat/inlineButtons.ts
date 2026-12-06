/**
 * Inline micro-buttons in an agent reply: `[btn:label](target)` (secondary, outlined) and
 * `[btn!:label](target)` (primary, solid). A target is either a web page (`https://…`, `http://…`)
 * or `prompt:<instruction>`, a quick reply that sends the instruction to the open conversation.
 *
 * The native Markdown view cannot host React controls inside its text, so a reply is split into
 * Markdown runs and button rows: the buttons of one paragraph (blank-line block) leave its prose and
 * sit together in one wrapping row right after it. A button written mid-sentence keeps its label as
 * plain words there, so the sentence still reads. Any other scheme (`javascript:`, `data:`, `intent:`
 * …) never becomes a button; only its label stays, as plain words. Code spans and fenced code are
 * literal text and are never read for buttons. While a reply streams, an unfinished `[btn…` at its
 * end is held back instead of flashing half the syntax. Pure, for tests.
 */

export type InlineButtonStyle = 'primary' | 'secondary';
export type InlineButtonTarget = {kind: 'url'; url: string} | {kind: 'prompt'; prompt: string};
export interface InlineButton {
  /** Stable while a reply streams: the token's offset in the reply. */
  key: string;
  label: string;
  style: InlineButtonStyle;
  target: InlineButtonTarget;
}
export type InlineSegment =
  | {kind: 'markdown'; text: string}
  | {kind: 'buttons'; buttons: InlineButton[]};

const MAX_URL = 2048;
const MAX_PROMPT = 4000;
/** One reply never turns into a control panel; extra buttons keep only their words. */
export const MAX_INLINE_BUTTONS = 9;

 
const CONTROL = /[\u0000-\u001f\u007f]/;
const HOST = /^(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*|\[[0-9A-Fa-f:.]+\])(?::\d{1,5})?$/;

/** A web address a button may open: http(s), a host, no credentials, whitespace or control characters. */
export function safeButtonUrl(raw: string): string | null {
  let url = raw.trim();
  if (url.startsWith('<') && url.endsWith('>')) url = url.slice(1, -1).trim();
  if (!url || url.length > MAX_URL || CONTROL.test(url) || /\s/.test(url)) return null;
  const match = /^https?:\/\/([^/?#]*)/i.exec(url);
  if (!match || match[1].includes('@') || !HOST.test(match[1])) return null;
  return url;
}

/** The `(target)` of a button, or null when it may not become one. */
export function parseInlineButtonTarget(target: string, label: string): InlineButtonTarget | null {
  const text = target.trim();
  if (/^prompt:/i.test(text)) {
    const prompt = text.slice('prompt:'.length).trim() || label.trim();
    return prompt && prompt.length <= MAX_PROMPT && !CONTROL.test(prompt) ? {kind: 'prompt', prompt} : null;
  }
  const url = safeButtonUrl(text);
  return url ? {kind: 'url', url} : null;
}

/** True when the reply may hold button syntax (complete, or unfinished at its streaming end). */
export const hasInlineButtonSyntax = (text: string): boolean => /\[btn!?:/.test(text) || /\[[btn!:]*$/.test(text);

/**
 * Characters that are literal code: fenced blocks (an unclosed fence runs to the end) and inline
 * code spans. A streaming reply's unmatched backtick run is treated as an opening span too, so a
 * button typed inside code that has not closed yet never flashes as a button.
 */
export function codeMask(text: string, streaming = false): Uint8Array {
  const mask = new Uint8Array(text.length);
  let fence: {char: string; size: number} | null = null;
  let lineStart = 0;
  // Ranges outside fences, scanned for code spans afterwards.
  const prose: [number, number][] = [];
  let proseStart = 0;
  while (lineStart <= text.length) {
    const newline = text.indexOf('\n', lineStart);
    const lineEnd = newline < 0 ? text.length : newline;
    const line = text.slice(lineStart, lineEnd);
    const marker = /^ {0,3}(`{3,}|~{3,})/.exec(line);
    if (fence) {
      mask.fill(1, lineStart, newline < 0 ? lineEnd : lineEnd + 1);
      if (marker && marker[1][0] === fence.char && marker[1].length >= fence.size && !line.slice(marker[0].length).trim()) {
        fence = null;
        proseStart = newline < 0 ? text.length : lineEnd + 1;
      }
    } else if (marker && !(marker[1][0] === '`' && line.slice(marker[0].length).includes('`'))) {
      prose.push([proseStart, lineStart]);
      fence = {char: marker[1][0], size: marker[1].length};
      mask.fill(1, lineStart, newline < 0 ? lineEnd : lineEnd + 1);
    }
    if (newline < 0) break;
    lineStart = newline + 1;
  }
  if (!fence) prose.push([proseStart, text.length]);
  for (const [start, end] of prose) {
    const runs = [...text.slice(start, end).matchAll(/`+/g)].map(run => ({at: start + run.index, size: run[0].length}));
    for (let index = 0; index < runs.length; index++) {
      const open = runs[index];
      if (open.at > 0 && text[open.at - 1] === '\\') continue;
      const close = runs.findIndex((run, at) => at > index && run.size === open.size);
      // A code span never crosses a blank line.
      const closeAt = close < 0 ? -1 : runs[close].at;
      if (closeAt >= 0 && !/\n[ \t]*\n/.test(text.slice(open.at, closeAt))) {
        mask.fill(1, open.at, closeAt + open.size);
        index = close;
      } else if (streaming && end === text.length && !/\n[ \t]*\n/.test(text.slice(open.at))) {
        mask.fill(1, open.at, text.length);
        break;
      }
    }
  }
  return mask;
}

interface Token {start: number; end: number; label: string; style: InlineButtonStyle; target: InlineButtonTarget | null}

const PREFIX = /\[btn(!)?:([^\]\n]{1,80})\]\(/y;

function escaped(text: string, at: number): boolean {
  let slashes = 0;
  for (let index = at - 1; index >= 0 && text[index] === '\\'; index--) slashes++;
  return slashes % 2 === 1;
}

/** The button token starting exactly at `at`, if its syntax is complete. */
function tokenAt(text: string, at: number): Token | null {
  if (text[at] !== '[' || escaped(text, at)) return null;
  PREFIX.lastIndex = at;
  const prefix = PREFIX.exec(text);
  if (!prefix) return null;
  const label = prefix[2].trim();
  if (!label) return null;
  let index = at + prefix[0].length, depth = 1;
  while (index < text.length && text[index] !== '\n') {
    if (text[index] === '\\' && index + 1 < text.length) { index += 2; continue; }
    if (text[index] === '(') depth++;
    else if (text[index] === ')' && --depth === 0) break;
    index++;
  }
  if (depth !== 0 || index >= text.length || text[index] !== ')') return null;
  const target = text.slice(at + prefix[0].length, index);
  return {start: at, end: index + 1, label, style: prefix[1] ? 'primary' : 'secondary', target: parseInlineButtonTarget(target, label)};
}

// `[`, `[b`, `[bt`, `[btn`, `[btn!`, `[btn:lab`, `[btn:label]`, `[btn:label](prompt:hal`
const UNFINISHED = /^\[(?:b(?:t(?:n(?:!?(?::[^\]\n]*(?:\](?:\([^\n]*)?)?)?)?)?)?)?$/;

/** A streaming reply without the unfinished button syntax at its end (the last line only). */
export function hideUnfinishedButton(text: string, mask = codeMask(text, true)): string {
  let index = text.lastIndexOf('\n') + 1;
  while (index < text.length) {
    if (text[index] !== '[' || mask[index] || escaped(text, index)) { index++; continue; }
    const token = tokenAt(text, index);
    if (token) { index = token.end; continue; }
    if (UNFINISHED.test(text.slice(index))) return text.slice(0, index).replace(/[ \t]+$/, '');
    index++;
  }
  return text;
}

/** Label words that never form Markdown of their own. */
const plain = (label: string) => label.replace(/[\\[\]*_`<>~|!#]/g, '\\$&');

/** Blank-line blocks outside fenced code: [start, end) ranges covering the whole text. */
function blocks(text: string, mask: Uint8Array): [number, number][] {
  const out: [number, number][] = [];
  let start = 0;
  for (const blank of text.matchAll(/\n[ \t]*\n/g)) {
    if (mask[blank.index] && mask[blank.index + blank[0].length - 1]) continue;
    const end = blank.index + 1;
    if (end > start) out.push([start, end]);
    start = end;
  }
  out.push([start, text.length]);
  return out;
}

/**
 * Splits a reply into Markdown runs and button rows. With [streaming], an unfinished button at the
 * end is held back first. A reply without buttons comes back as one Markdown run, unchanged.
 */
export function splitInlineButtons(raw: string, streaming = false): InlineSegment[] {
  if (!hasInlineButtonSyntax(raw)) return raw ? [{kind: 'markdown', text: raw}] : [];
  const text = streaming ? hideUnfinishedButton(raw) : raw;
  const mask = codeMask(text, streaming);
  const tokens: Token[] = [];
  for (let index = text.indexOf('[btn'); index >= 0 && index < text.length; index = text.indexOf('[btn', index)) {
    const token = mask[index] ? null : tokenAt(text, index);
    if (token) { tokens.push(token); index = token.end; } else index++;
  }
  if (!tokens.length) return text ? [{kind: 'markdown', text}] : [];

  const segments: InlineSegment[] = [];
  let pending = '', copied = 0, count = 0;
  const pushMarkdown = (value: string) => {
    if (!value.trim()) return;
    const last = segments.at(-1);
    if (last?.kind === 'markdown') last.text += value; else segments.push({kind: 'markdown', text: value});
  };
  for (const [start, end] of blocks(text, mask)) {
    const own = tokens.filter(token => token.start >= start && token.end <= end);
    if (!own.length) continue;
    pending += text.slice(copied, start);
    const row: InlineButton[] = [];
    let prose = '', at = start;
    for (let index = 0; index < own.length;) {
      // A chain: buttons separated only by spaces on one line.
      let last = index;
      while (last + 1 < own.length && /^[ \t]*$/.test(text.slice(own[last].end, own[last + 1].start))) last++;
      const lineEnd = text.indexOf('\n', own[last].end);
      const rest = text.slice(own[last].end, lineEnd < 0 || lineEnd > end ? end : lineEnd);
      const trailing = !rest.trim();
      // Words that stay in the prose: every label mid-sentence, only refused ones at a line's end.
      const words: string[] = [];
      for (let token = index; token <= last; token++) {
        const item = own[token];
        if (item.target && count < MAX_INLINE_BUTTONS) {
          count++;
          row.push({key: String(item.start), label: item.label, style: item.style, target: item.target});
          if (!trailing) words.push(plain(item.label));
        } else words.push(plain(item.label));
      }
      const before = text.slice(at, own[index].start);
      if (trailing && !words.length) {
        // The chain ends its line: drop it with the spaces before it, and the line when nothing else is on it.
        const kept = before.replace(/[ \t]+$/, '');
        const lineOnly = kept === '' ? /(^|\n)$/.test(prose) : kept.endsWith('\n');
        prose += kept;
        at = own[last].end + rest.length;
        if (lineOnly && text[at] === '\n') at++;
      } else {
        prose += before + words.join(' ');
        at = own[last].end;
      }
      index = last + 1;
    }
    prose += text.slice(at, end);
    copied = end;
    if (!row.length) { pending += prose; continue; }
    // Keep the block's own line break so the next run starts a new paragraph.
    pushMarkdown(pending + prose.replace(/\s+$/, ''));
    pending = '';
    segments.push({kind: 'buttons', buttons: row});
  }
  pushMarkdown(pending + text.slice(copied));
  return segments;
}

export type PressState = 'idle' | 'sending' | 'sent';

/**
 * Guards prompt buttons against double sends. The first tap of a button claims it synchronously,
 * so a second tap before React re-renders is ignored; a confirmed send stays sent (the button shows
 * it is done), a failed one returns to idle for a retry. Remembered per reply across remounts.
 */
export class PromptLatch {
  private readonly states = new Map<string, PressState>();
  private readonly limit: number;
  constructor(limit = 500) { this.limit = limit; }
  state(key: string): PressState { return this.states.get(key) ?? 'idle'; }
  /** Claims the button; false when it is already sending or sent. */
  begin(key: string): boolean {
    if (this.state(key) !== 'idle') return false;
    this.states.set(key, 'sending');
    if (this.states.size > this.limit) this.states.delete(this.states.keys().next().value!);
    return true;
  }
  finish(key: string, sent: boolean): void {
    if (this.states.get(key) !== 'sending') return;
    if (sent) this.states.set(key, 'sent'); else this.states.delete(key);
  }
}

/** Runs one prompt tap through [latch]: at most one send per button, a retry only after a failure. */
export async function pressPrompt(latch: PromptLatch, key: string, prompt: string,
  send: (prompt: string) => Promise<boolean> | boolean, changed: () => void = () => {}): Promise<PressState> {
  if (!latch.begin(key)) return latch.state(key);
  changed();
  let sent = false;
  try { sent = (await send(prompt)) === true; } catch { sent = false; }
  latch.finish(key, sent);
  changed();
  return latch.state(key);
}
