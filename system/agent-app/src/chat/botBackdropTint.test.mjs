import test from 'node:test';
import assert from 'node:assert/strict';
import {
  BOT_BACKDROP_TINTS,
  BOT_TINT_KEYS,
  ICON_TO_TINT,
  botBackdropGradient,
  resolveBotTintKey,
} from './botBackdropTint.ts';
import {PROJECT_ICONS} from '../model/projects.ts';

/** Parses #RRGGBB into [r, g, b] in 0..255. */
const rgb = hex => [1, 3, 5].map(at => parseInt(hex.slice(at, at + 2), 16));

/** Alpha-blends a foreground #RRGGBB at [alpha] over an opaque #RRGGBB background. */
const blend = (fg, alpha, bg) => {
  const f = rgb(fg), b = rgb(bg);
  return f.map((channel, i) => channel * alpha + b[i] * (1 - alpha));
};

/** Relative luminance of an [r, g, b] tuple (0..255). */
const luminance = channels => channels
  .map(v => v / 255)
  .map(c => c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4)
  .reduce((sum, c, i) => sum + c * [0.2126, 0.7152, 0.0722][i], 0);

/** WCAG contrast ratio between two [r, g, b] colours. */
const contrast = (a, b) => {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (hi + 0.05) / (lo + 0.05);
};

test('Single Chat (null / undefined) keeps the default translucent backdrop untouched', () => {
  assert.equal(resolveBotTintKey(null), null);
  assert.equal(resolveBotTintKey(undefined), null);
  assert.equal(botBackdropGradient(null, 'dark'), null);
  assert.equal(botBackdropGradient(null, 'light'), null);
  assert.equal(botBackdropGradient(undefined, 'dark'), null);
  assert.equal(botBackdropGradient(undefined, 'light'), null);
});

test('all 8 Bot avatar icons and colour keys map 1:1 to unique light and dark translucent gradients', () => {
  assert.equal(BOT_TINT_KEYS.length, 8);
  assert.equal(PROJECT_ICONS.length, 8);

  const darkSignatures = new Set();
  const lightSignatures = new Set();

  for (const icon of PROJECT_ICONS) {
    const key = ICON_TO_TINT[icon];
    assert.ok(BOT_TINT_KEYS.includes(key), `${icon} maps to a known tint key`);
    assert.equal(resolveBotTintKey({icon}), key);
    assert.equal(resolveBotTintKey({color: key}), key);
    assert.equal(resolveBotTintKey({avatar: key}), key);
    assert.equal(resolveBotTintKey({avatar: icon}), key);

    const dark = botBackdropGradient({icon}, 'dark');
    const light = botBackdropGradient({icon}, 'light');
    assert.ok(dark && light);
    assert.equal(dark.key, key);
    assert.equal(dark.appearance, 'dark');
    assert.equal(light.key, key);
    assert.equal(light.appearance, 'light');

    const darkSig = dark.stops.map(s => `${s.offset}:${s.color}@${s.opacity}`).join('|');
    const lightSig = light.stops.map(s => `${s.offset}:${s.color}@${s.opacity}`).join('|');
    assert.notEqual(darkSig, lightSig, `${key} dark and light gradients differ`);
    darkSignatures.add(darkSig);
    lightSignatures.add(lightSig);
  }

  assert.equal(darkSignatures.size, 8, 'all 8 dark gradients are unique');
  assert.equal(lightSignatures.size, 8, 'all 8 light gradients are unique');
});

test('resolves explicit color > avatar > icon, case-insensitively', () => {
  assert.equal(resolveBotTintKey({color: ' MINT ', avatar: 'pink', icon: 'folder', id: 'bot-1'}), 'mint');
  assert.equal(resolveBotTintKey({avatar: 'Lavender', icon: 'code', id: 'bot-1'}), 'lavender');
  assert.equal(resolveBotTintKey({icon: 'FLASK', id: 'bot-1'}), 'pink');
  assert.equal(resolveBotTintKey({color: 'unknown', avatar: 'rocket', id: 'bot-1'}), 'coral');
});

test('unconfigured Bot colours fall back stably by id hash, or amber when id is absent', () => {
  const first = resolveBotTintKey({id: 'bot-alpha'});
  assert.ok(first && BOT_TINT_KEYS.includes(first));
  assert.equal(resolveBotTintKey({id: 'bot-alpha'}), first, 'deterministic across calls');
  assert.equal(resolveBotTintKey({id: '  bot-alpha  ', icon: 'unknown'}), first, 'trims id and ignores unknown icon');

  const seen = new Set();
  for (let i = 0; i < 64; i += 1) seen.add(resolveBotTintKey({id: `bot-${i}`}));
  assert.equal(seen.size, 8, 'id hash distributes across all 8 palettes');

  assert.equal(resolveBotTintKey({}), 'amber', 'empty Bot source matches BOT_LOOKS.folder default');
  assert.equal(resolveBotTintKey({id: '   ', icon: ''}), 'amber');
});

test('all 8 translucent gradients stay airy and preserve WCAG text contrast in dark and light modes', () => {
  for (const key of BOT_TINT_KEYS) {
    const {dark, light} = BOT_BACKDROP_TINTS[key];

    // Stops taper smoothly from top to bottom and remain translucent.
    assert.ok(dark.stops[0].opacity <= 0.25 && dark.stops[0].opacity > dark.stops[1].opacity);
    assert.ok(dark.stops[1].opacity > dark.stops[2].opacity && dark.stops[2].opacity > 0);
    assert.ok(light.stops[0].opacity <= 0.35 && light.stops[0].opacity > light.stops[1].opacity);
    assert.ok(light.stops[1].opacity > light.stops[2].opacity && light.stops[2].opacity > 0);

    // Worst-case surface is at the strongest (top) stop over each mode's fallback canvas.
    const darkSurface = blend(dark.stops[0].color, dark.stops[0].opacity, '#121212');
    const darkPrimary = blend('#FFFFFF', 0.92, '#121212');
    const darkSecondary = blend('#FFFFFF', 0.80, '#121212');
    assert.ok(contrast(darkPrimary, darkSurface) >= 7, `${key} dark primary contrast`);
    assert.ok(contrast(darkSecondary, darkSurface) >= 4.5, `${key} dark secondary contrast`);

    const lightSurface = blend(light.stops[0].color, light.stops[0].opacity, '#E3E3E3');
    const lightPrimary = blend('#000000', 0.92, '#E3E3E3');
    const lightSecondary = blend('#000000', 0.80, '#E3E3E3');
    assert.ok(contrast(lightPrimary, lightSurface) >= 7, `${key} light primary contrast`);
    assert.ok(contrast(lightSecondary, lightSurface) >= 4.5, `${key} light secondary contrast`);
  }
});
