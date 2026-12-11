/**
 * The live desktop's app index: apps by initial letter (Latin as is, Chinese by pinyin) for the 3D deck
 * and its letter rail, and the search both modes share. Pure, so node tests pin it.
 */
import type {HomeApp} from './homeBridgeContract';

/** The bucket for digits, symbols and anything without a letter. Last on the rail. */
export const OTHER = '#';

/**
 * Chinese names file under their pinyin initial without a pinyin table: the platform's pinyin collator
 * already knows the order, so a character belongs to the last letter whose group it does not sort
 * before. Two ways to find the groups, checked against known characters before either is trusted:
 * CLDR's own index markers (U+FDD0 + letter, what ICU's alphabetic index uses), else the first
 * character of each group. No word starts with I, U or V.
 */
const PINYIN_LETTERS = 'ABCDEFGHJKLMNOPQRSTWXYZ';
const PINYIN_FIRSTS = Array.from('吖丷嚓咑妸发旮哈丌咔垃呣拏喔妑七呥仨他屲夕丫帀');
const RAIL = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ' + OTHER;

const isHan = (char: string): boolean => /[\u3400-\u9fff]/.test(char);

export interface Sorter {
  compare(a: string, b: string): number;
  /** The pinyin initial of a Han character, or null when this engine cannot tell (then it files under `#`). */
  hanInitial(char: string): string | null;
}

const plainCompare = (a: string, b: string): number => {
  const x = a.toLowerCase(), y = b.toLowerCase();
  return x < y ? -1 : x > y ? 1 : 0;
};

/** Known answers a candidate must give before it is used: one mistake and Chinese names go to `#` instead. */
const PROBES: readonly [string, string][] = [['阿', 'A'], ['吗', 'M'], ['浏', 'L'], ['日', 'R'], ['微', 'W'], ['支', 'Z']];

function pinyinInitials(compare: (a: string, b: string) => number): ((char: string) => string | null) | null {
  const candidates: ((char: string) => string | null)[] = [
    char => { for (let i = PINYIN_LETTERS.length - 1; i >= 0; i--) if (compare(char, '\uFDD0' + PINYIN_LETTERS[i]) > 0) return PINYIN_LETTERS[i]; return null; },
    char => { for (let i = PINYIN_FIRSTS.length - 1; i >= 0; i--) if (compare(char, PINYIN_FIRSTS[i]) >= 0) return PINYIN_LETTERS[i]; return null; },
  ];
  return candidates.find(initial => PROBES.every(([char, letter]) => initial(char) === letter)) ?? null;
}

/**
 * The platform's pinyin collator when it has one and it behaves, else a plain case-insensitive order
 * under which Chinese names go to the `#` bucket.
 */
export function createSorter(): Sorter {
  try {
    if (typeof Intl !== 'undefined' && typeof Intl.Collator === 'function') {
      const collator = new Intl.Collator('zh-Hans-u-co-pinyin', {numeric: true, sensitivity: 'base'});
      const compare = (a: string, b: string) => collator.compare(a, b);
      const hanInitial = pinyinInitials(compare);
      if (hanInitial) return {compare, hanInitial};
      const basic = new Intl.Collator(undefined, {numeric: true, sensitivity: 'base'});
      return {compare: (a, b) => basic.compare(a, b), hanInitial: () => null};
    }
  } catch { /* no usable Intl on this engine */ }
  return {compare: plainCompare, hanInitial: () => null};
}

/** The rail letter an app name files under: A–Z, or `#`. */
export function initialOf(label: string, sorter: Sorter): string {
  const first = Array.from(label.trim())[0] ?? '';
  if (!first) return OTHER;
  let base = first;
  // É files under E.
  try { base = Array.from(first.normalize('NFD'))[0] ?? first; } catch { /* keep the character */ }
  const upper = base.toUpperCase();
  if (upper.length === 1 && upper >= 'A' && upper <= 'Z') return upper;
  return (isHan(first) ? sorter.hanInitial(first) : null) ?? OTHER;
}

export interface AppSection {letter: string; start: number; count: number}

export interface AppIndex {
  /** Apps by initial (A–Z, then `#`), then by name. */
  apps: HomeApp[];
  /** Each app's initial, parallel to `apps`. */
  initials: string[];
  /** The initials present, in rail order, with where each starts in `apps`. */
  sections: AppSection[];
}

export function buildIndex(apps: readonly HomeApp[], sorter: Sorter): AppIndex {
  const filed = apps.map(app => ({app, initial: initialOf(app.label, sorter)}));
  filed.sort((a, b) => RAIL.indexOf(a.initial) - RAIL.indexOf(b.initial) || sorter.compare(a.app.label, b.app.label) || plainCompare(a.app.packageName, b.app.packageName));
  const sections: AppSection[] = [];
  filed.forEach(({initial}, i) => {
    const last = sections[sections.length - 1];
    if (last && last.letter === initial) last.count++;
    else sections.push({letter: initial, start: i, count: 1});
  });
  return {apps: filed.map(f => f.app), initials: filed.map(f => f.initial), sections};
}

/** Where a letter's apps start; a letter with no apps answers the next one that has some (the last, past the end). */
export function sectionStart(index: AppIndex, letter: string): number {
  if (index.sections.length === 0) return 0;
  const wanted = RAIL.indexOf(letter);
  const next = index.sections.find(section => RAIL.indexOf(section.letter) >= wanted);
  return (next ?? index.sections[index.sections.length - 1]).start;
}

const WORD_START = /[\s\-_.·/()（）【】「」]+/;

/**
 * Apps matching what the user typed, best first: the name starts with it, a word in the name starts
 * with it, the name contains it, or (from two letters on) the package's last segment starts with it,
 * which finds an app by its own name when its label is translated. One letter also finds the names
 * filed under it, so `w` reaches 微信. An empty query is every app, in the order given.
 */
export function searchApps(apps: readonly HomeApp[], query: string, sorter: Sorter): HomeApp[] {
  const q = query.trim().toLowerCase();
  if (!q) return [...apps];
  const ranked: {app: HomeApp; rank: number; at: number}[] = [];
  apps.forEach((app, at) => {
    const label = app.label.toLowerCase();
    let rank = -1;
    if (label.startsWith(q)) rank = 0;
    else if (label.split(WORD_START).some(word => word.startsWith(q))) rank = 1;
    else if (label.includes(q)) rank = 2;
    else if (q.length === 1 && initialOf(app.label, sorter).toLowerCase() === q) rank = 2;
    else if (q.length >= 2 && (app.packageName.split('.').pop() ?? '').toLowerCase().startsWith(q)) rank = 3;
    if (rank >= 0) ranked.push({app, rank, at});
  });
  return ranked.sort((a, b) => a.rank - b.rank || a.at - b.at).map(r => r.app);
}
