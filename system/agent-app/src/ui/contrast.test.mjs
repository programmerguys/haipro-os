import test from 'node:test';
import assert from 'node:assert/strict';
import {backdropFor, readableTone, readableIconAsset} from './contrast.ts';
import {ICONS} from './icons.ts';
import {tones} from './tokens.ts';

// BUG-0064: the reported FEED LAB card, unchanged.
const card = {
  root: 'main', elements: {
    main: {type: 'Column', props: {gap: 12}, children: ['header', 'hero', 'footer']},
    header: {type: 'AppHeader', props: {title: 'TAKU / FEED LAB', trailing: '視覺實驗', trailingIcon: 'sparkle'}, children: []},
    hero: {type: 'Inset', props: {fill: 'surface-900', radius: 24}, children: ['hero-content']},
    'hero-content': {type: 'Column', props: {gap: 16, padding: 16}, children: ['eyebrow', 'headline', 'sparkline', 'description']},
    eyebrow: {type: 'Text', props: {text: 'F E E D   /   E X P E R I M E N T', variant: 'body-sm-medium', tone: 'inverseSoft'}, children: []},
    headline: {type: 'Text', props: {text: '靈感，\n不止一面。', variant: 'heading-2xl', tone: 'inverse'}, children: []},
    sparkline: {type: 'Image', props: {src: 'asset:feed/icons/sparkle-white.svg', alt: '星芒裝飾', width: 48, height: 48, fit: 'contain'}, children: []},
    description: {type: 'Text', props: {text: '這是一張 Feed 測試卡片', variant: 'body-lg', tone: 'inverseSoft'}, children: []},
    footer: {type: 'Row', props: {justify: 'between', align: 'center', gap: 8}, children: ['edition', 'date']},
    edition: {type: 'Text', props: {text: 'DESIGN STUDY  /  01', variant: 'body-sm-medium', tone: 'secondary'}, children: []},
    date: {type: 'Text', props: {text: '2026-11-18', variant: 'body-sm', tone: 'tertiary'}, children: []},
  },
};

/** The registry's walk: containers pass their backdrop down; Cover children sit on a photo. */
function textColors(spec, rootBackdrop = 'light') {
  const colors = {};
  const visit = (id, backdrop) => {
    const element = spec.elements[id];
    if (element.type === 'Text' || element.type === 'Value') colors[id] = tones[readableTone(element.props.tone, backdrop)];
    const next = element.type === 'Cover' ? 'photo' : ['Column', 'Row', 'Inset'].includes(element.type) ? backdropFor(element.props.fill, backdrop) : backdrop;
    for (const child of element.children ?? []) visit(child, next);
  };
  visit(spec.root, rootBackdrop);
  return colors;
}
const white = color => /^(#fff(fff)?|rgba\(255,255,255,)/i.test(color);

test('none of its text is white on the light card', () => {
  const colors = textColors(card);
  for (const [id, color] of Object.entries(colors)) assert.ok(!white(color), `${id} is ${color}`);
  assert.equal(colors.headline, tones.primary);
  assert.equal(colors.eyebrow, tones.secondary);
  assert.equal(colors.description, tones.secondary);
  assert.equal(colors.edition, tones.secondary, 'readable tones are unchanged');
  assert.equal(colors.date, tones.tertiary);
});

test('white fills keep a light backdrop; tints keep the one beneath', () => {
  for (const fill of ['white', 'surface-900', 'surface-800']) assert.equal(backdropFor(fill, 'light'), 'light');
  for (const fill of [undefined, 'none', 'content-100', 'surface-200', 'surface-600']) {
    assert.equal(backdropFor(fill, 'light'), 'light');
    assert.equal(backdropFor(fill, 'photo'), 'photo');
  }
  assert.equal(backdropFor('foreground', 'light'), 'dark');
});

test('only tones that would vanish change; photos and accents keep what the card asked for', () => {
  assert.equal(readableTone('inverseMuted', 'light'), 'tertiary');
  assert.equal(readableTone(undefined, 'light'), 'primary');
  for (const tone of ['primary', 'secondary', 'brand', 'green', 'link']) assert.equal(readableTone(tone, 'light'), tone);
  for (const tone of ['inverse', 'inverseSoft', 'primary']) assert.equal(readableTone(tone, 'photo'), tone);
  assert.equal(readableTone('primary', 'dark'), 'inverse');
  assert.equal(readableTone('inverse', 'dark'), 'inverse');
  assert.equal(readableTone('brand', 'dark'), 'brand');
});

test('white text over a Cover photo stays white', () => {
  const media = {root: 'cover', elements: {
    cover: {type: 'Cover', props: {src: 'asset:feed/icons/sparkle-white.svg'}, children: ['title']},
    title: {type: 'Text', props: {text: 'Tonight', tone: 'inverse'}, children: []},
  }};
  assert.equal(textColors(media).title, tones.inverse);
});

test('the reported white sparkle and bundled white glyphs remain visible on a light card', () => {
  assert.equal(readableIconAsset(card.elements.sparkline.props.src, 'light'), 'asset:feed/icons/sparkle-dark.svg');
  for (const name of ['sparkle', 'lightning', 'play']) {
    const src = `asset:feed/icons/${name}-white.svg`;
    assert.equal(readableIconAsset(src, 'light'), `asset:feed/icons/${name}-dark.svg`);
    for (const backdrop of ['dark', 'photo']) assert.equal(readableIconAsset(src, backdrop), src);
  }
  // Icon nodes name glyphs; every white one in the catalog has a dark variant for the light card.
  for (const [name, file] of Object.entries(ICONS)) if (/-white\.svg$/.test(file)) {
    assert.match(readableIconAsset(`asset:feed/${file}`, 'light'), /-dark\.svg$/, name);
  }
  for (const src of ['asset:feed/icons/heart.svg', 'https://example.com/photo.png', 'asset:feed/app/logo.svg']) {
    assert.equal(readableIconAsset(src, 'light'), src, 'app artwork is not recoloured');
  }
});
