/**
 * The 3D deck's geometry and motion. App cards ride a ring that is seen at an angle: the card at the
 * near point is the focus, its neighbours turn away and shrink along the arc, and the far side shows
 * small and dim behind them. This module answers, for any scroll position, where each card sits and
 * how it is turned (as interpolation tables the native animation driver runs without JavaScript),
 * which card a tap lands on, and where a fling comes to rest. Pure, so node tests pin the numbers.
 *
 * Units: `travel` is dp of finger movement along the track; one slot (card to card) is `slot` dp, so
 * a drag moves the focused card with the finger. A card's `offset` is how many slots it is from the
 * focus (positive: not reached yet).
 */

export interface Vec {x: number; y: number}

export interface DeckGeometry {
  /** The stage the deck is drawn in, dp. */
  width: number;
  height: number;
  /** The card at the focus; every card is laid out at this size and drawn smaller away from it. */
  card: {width: number; height: number};
  /** The app icon on a card, dp: no larger than the 48 dp artwork takes without going soft. Away from the focus a card is this icon alone. */
  icon: number;
  /** Centre of the focused card. */
  focus: Vec;
  /** Unit vector along the track at the focus, toward the cards not reached yet. */
  tangent: Vec;
  /** Unit vector from the focus toward the far side of the ring. */
  normal: Vec;
  /** Ring radius, dp. */
  radius: number;
  /** How open the ring looks: the far side sits `2 * radius * tilt` from the focus. */
  tilt: number;
  /** Places round the whole ring. */
  places: number;
  /** Cards mounted on each side of the focus (half the ring). */
  reach: number;
  /** Extra ring angle the cards part by round the focus, radians: the focused card stands clear of its neighbours. */
  part: number;
  /** True when there are more apps than places on the ring, so cards fade out before the far point. */
  seam: boolean;
  /** Camera distance from the focus, dp: a card `d` dp deeper draws at `focal / (focal + d)`. */
  focal: number;
  /** Finger travel per slot, dp. */
  slot: number;
  /** How far a card at the ring's side turns away, radians. */
  turn: number;
  /** Each card's own camera distance for its turn, dp. */
  perspective: number;
  /** A card's size away from the focus, as a share of its size on it (cards are laid out at focus size, so the focus is drawn 1:1). */
  rest: number;
}

export interface DeckPose {
  /** Card centre in the stage, dp. */
  x: number;
  y: number;
  scale: number;
  /** Degrees. */
  rotateX: number;
  rotateY: number;
  opacity: number;
  /** 1 on the focus, 0 a slot away: drives the highlight. */
  glow: number;
  /** Ring angle of this card, radians (0 at the focus, ±π at the far point). */
  angle: number;
}

/** Places on the ring when there are more apps than fit around it. */
export const RING_PLACES = 12;
/** Angle of the track at the focus above the horizontal, degrees: steep, so the natural swipe is mostly vertical. */
export const TRACK_ANGLE = 62;
const DEG = Math.PI / 180;
/** How sharply the cards part round the focus (per slot). */
const PART_RATE = 1.8;

const clamp = (value: number, low: number, high: number) => Math.min(high, Math.max(low, value));
const smooth = (t: number) => { const c = clamp(t, 0, 1); return c * c * (3 - 2 * c); };

/**
 * The deck for a stage of this size holding `count` apps. Up to [RING_PLACES] apps sit round the
 * whole ring, so it turns without a seam; more than that share twelve places and change hands at the
 * far point, where cards are faded out.
 */
export function deckGeometry(width: number, height: number, count: number, trackAngle: number = TRACK_ANGLE): DeckGeometry {
  const w = Number.isFinite(width) && width > 0 ? width : 360;
  const h = Number.isFinite(height) && height > 0 ? height : 420;
  const places = clamp(Math.round(count) || 1, 1, RING_PLACES);
  const tangent = {x: Math.cos(trackAngle * DEG), y: Math.sin(trackAngle * DEG)};
  // Perpendicular to the track, pointing up: the far side sits above the focus, so the ring reads as lying back.
  const normal = {x: tangent.y, y: -tangent.x};
  const tilt = 0.46;
  const rest = 0.9;
  const iconFor = (cardWidth: number) => Math.round(Math.min(60, cardWidth * 0.44));
  const wanted = clamp(Math.min(w * 0.36, h * 0.32), 112, 148);
  // Away from the focus a card is its icon alone: that is what has to stay inside the stage. The ring's ellipse
  // (radius along the track, radius × tilt across it) plus an icon each way must fit.
  const satellite = iconFor(wanted) * rest;
  const fitX = (w - satellite) / (2 * Math.hypot(tangent.x, normal.x * tilt));
  const fitY = (h - satellite) / (2 * Math.hypot(tangent.y, normal.y * tilt));
  const radius = Math.round(clamp(Math.min(fitX, fitY), 96, 260));
  // On a short stage the ring is small, and the focused card shrinks with it so it still stands clear of its neighbours.
  const cardWidth = Math.round(Math.max(72, Math.min(wanted, radius * 0.72)));
  const card = {width: cardWidth, height: Math.round(cardWidth * 1.3)};
  const icon = iconFor(cardWidth);
  // Centre the ellipse in the stage; the focus is its near point.
  const focus = {x: w / 2 - normal.x * radius * tilt, y: h / 2 - normal.y * radius * tilt};
  const g: DeckGeometry = {
    width: w, height: h, card, icon, focus, tangent, normal, radius, tilt, places,
    reach: places / 2,
    seam: count > RING_PLACES,
    part: places >= 4 ? 24 * DEG : 0,
    focal: radius * 2.6,
    slot: 96,
    turn: 50 * DEG,
    perspective: 760,
    rest,
  };
  // Geared a little: a card to card step takes 0.7 of the distance the focused card travels to become the neighbour,
  // so the ring keeps up with a short thumb stroke without running away from the finger.
  g.slot = Math.max(72, Math.round(g.radius * Math.sin(Math.min(deckAngle(g, 1), Math.PI / 2)) * 0.7));
  return g;
}

/**
 * Ring angle of the card `offset` slots from the focus: even spacing, plus the cards parting round
 * the focus (a card leaves the focus quickly and the rest close up), ±π exactly at the far point.
 */
export function deckAngle(g: DeckGeometry, offset: number): number {
  const o = clamp(Math.abs(offset), 0, g.reach);
  const even = o / g.reach;
  const parted = g.part > 0 ? Math.tanh(PART_RATE * o) / Math.tanh(PART_RATE * g.reach) : even;
  const share = g.part / Math.PI;
  return Math.sign(offset) * Math.PI * ((1 - share) * even + share * parted);
}

/** How visible a card is by ring angle: full near the focus, dim round the far side, gone at a seam. */
function opacityAt(g: DeckGeometry, angle: number): number {
  const a = Math.abs(angle) / DEG;
  const far = g.seam ? 0 : 0.62;
  const stops: readonly [number, number][] = [[0, 1], [70, 1], [110, 0.86], [150, 0.7], [g.seam ? 170 : 180, far], [180, far]];
  for (let i = 1; i < stops.length; i++) {
    const [a0, v0] = stops[i - 1], [a1, v1] = stops[i];
    if (a <= a1) return a1 === a0 ? v1 : v0 + (v1 - v0) * ((a - a0) / (a1 - a0));
  }
  return far;
}

/** Where the card `offset` slots from the focus sits and how it is turned. */
export function deckPose(g: DeckGeometry, offset: number): DeckPose {
  const angle = deckAngle(g, offset);
  const along = g.radius * Math.sin(angle);
  const depth = g.radius * (1 - Math.cos(angle));
  const glow = smooth(1 - Math.abs(offset));
  const scale = (g.focal / (g.focal + depth)) * (g.rest + (1 - g.rest) * glow);
  // Cards face out of the ring: flat at the focus, turned most at the ring's side, flat again (and small) at the far point.
  const turn = g.turn * Math.sin(angle);
  return {
    x: g.focus.x + g.tangent.x * along + g.normal.x * depth * g.tilt,
    y: g.focus.y + g.tangent.y * along + g.normal.y * depth * g.tilt,
    scale,
    rotateX: (-turn * g.tangent.y) / DEG,
    rotateY: (turn * g.tangent.x) / DEG,
    opacity: opacityAt(g, angle),
    glow,
    angle,
  };
}

export interface DeckTracks {
  /** Travel values, ascending. */
  inputRange: number[];
  /** Card translation from the focus (where every card is laid out), dp. */
  translateX: number[];
  translateY: number[];
  scale: number[];
  rotateX: string[];
  rotateY: string[];
  opacity: number[];
  glow: number[];
  /** The highlight band's travel across the card, dp: it crosses as the card passes the focus. */
  sheen: number[];
}

const round = (value: number, digits = 3) => { const k = 10 ** digits; return Math.round(value * k) / k; };

/** Offsets to sample a card's path at, from +reach down to -reach: close together where it moves fast (round the focus). */
export function deckSamples(g: DeckGeometry): number[] {
  const offsets: number[] = [];
  const finest = 1 / 32, coarsest = 1 / 4, most = 6 * DEG;
  let offset = g.reach;
  while (offset > -g.reach) {
    offsets.push(offset);
    const probe = 1 / 64;
    const speed = Math.abs(deckAngle(g, offset) - deckAngle(g, offset - probe)) / probe;
    const stride = clamp(speed > 0 ? most / speed : coarsest, finest, coarsest);
    // Land on whole and half slots: the focus pose and the hand-over point are sampled exactly.
    const next = Math.floor((offset - 1e-9) * 2) / 2;
    offset = Math.max(next, offset - stride);
  }
  offsets.push(-g.reach);
  return offsets;
}

/**
 * Interpolation tables for the card in `slot`, over the travel range in which it is mounted. Outside
 * that range the tables clamp, where the card is already invisible (seam) or at the far point.
 */
export function deckTracks(g: DeckGeometry, slot: number): DeckTracks {
  const tracks: DeckTracks = {inputRange: [], translateX: [], translateY: [], scale: [], rotateX: [], rotateY: [], opacity: [], glow: [], sheen: []};
  // Travel grows as the deck advances, so this card's offset falls from +reach to -reach.
  for (const offset of deckSamples(g)) {
    const pose = deckPose(g, offset);
    tracks.inputRange.push(round((slot - offset) * g.slot, 3));
    tracks.translateX.push(round(pose.x - g.focus.x, 2));
    tracks.translateY.push(round(pose.y - g.focus.y, 2));
    tracks.scale.push(round(pose.scale));
    tracks.rotateX.push(`${round(pose.rotateX, 2)}deg`);
    tracks.rotateY.push(`${round(pose.rotateY, 2)}deg`);
    tracks.opacity.push(round(pose.opacity));
    tracks.glow.push(round(pose.glow));
    tracks.sheen.push(round(clamp(offset, -1.25, 1.25) * g.card.width * 1.15, 2));
  }
  return tracks;
}

/** The app index a slot shows: slots run on without end, apps repeat round the ring. */
export function appAt(slot: number, count: number): number {
  if (count <= 0) return -1;
  return ((Math.round(slot) % count) + count) % count;
}

/** The slots to mount round `centre`, nearest first is not implied: ascending, and no app twice. */
export function deckWindow(centre: number, g: DeckGeometry, count: number): number[] {
  if (count <= 0) return [];
  const behind = Math.min(Math.ceil(g.reach), Math.floor((count - 1) / 2));
  const ahead = Math.min(Math.ceil(g.reach), Math.ceil((count - 1) / 2));
  const slots: number[] = [];
  for (let s = centre - behind; s <= centre + ahead; s++) slots.push(s);
  return slots;
}

/** The slot showing app `index` that is nearest to `fromSlot`: the short way round the ring. */
export function nearestSlot(fromSlot: number, index: number, count: number): number {
  if (count <= 0) return Math.round(fromSlot);
  const here = Math.round(fromSlot);
  let delta = (index - appAt(here, count)) % count;
  if (delta > count / 2) delta -= count;
  if (delta < -count / 2) delta += count;
  return here + delta;
}

/**
 * Finger movement turned into travel along the track. The swipe is read along the track's own
 * direction, with sideways movement counting for at least `sideways` of its length, so a plain
 * left/right swipe turns the ring as well as one along the arc. Up or left advances.
 */
export function dragTravel(g: DeckGeometry, dx: number, dy: number, sideways = 0.62): number {
  const gx = Math.max(Math.abs(g.tangent.x), sideways) * (g.tangent.x < 0 ? -1 : 1);
  return 0 - dx * gx - dy * g.tangent.y;
}

/** Per-millisecond velocity decay of a released deck. */
export const DECK_DECELERATION = 0.9972;
/** Below this release speed (dp/ms) the deck does not coast: it settles on the nearest card. */
export const DECK_MIN_FLING = 0.12;
/** A fling never carries the deck further than this many cards. */
export const DECK_MAX_COAST = 16;

export interface DeckRelease {
  /** Travel the deck comes to rest at: always exactly on a card. */
  rest: number;
  /** True when it coasts there (decay), false when it just settles (spring). */
  coast: boolean;
  /** The decay velocity (dp/ms) that stops exactly on `rest`. */
  velocity: number;
}

/**
 * What a release at `travel` with `velocity` (dp/ms, along the track) does. A real fling coasts as
 * far as its speed carries it, rounded to a card, with the launch speed adjusted by that rounding so
 * the decay ends on the card instead of beside it.
 */
export function deckRelease(g: DeckGeometry, travel: number, velocity: number, deceleration: number = DECK_DECELERATION): DeckRelease {
  const snap = (value: number) => Math.round(value / g.slot) * g.slot;
  if (!Number.isFinite(velocity) || Math.abs(velocity) < DECK_MIN_FLING) return {rest: snap(travel), coast: false, velocity: 0};
  const limit = DECK_MAX_COAST * g.slot;
  const coast = clamp(velocity / (1 - deceleration), -limit, limit);
  let rest = snap(travel + coast);
  // A flick always moves on at least one card, even when it started just short of half way.
  if (rest === snap(travel) && Math.abs(coast) > g.slot * 0.3) rest += Math.sign(coast) * g.slot;
  return {rest, coast: true, velocity: (rest - travel) * (1 - deceleration)};
}

export interface DeckHit {slot: number; offset: number}

/** A card away from the focus answers a touch this far round its icon, dp: a small far icon is still a fair target. */
const TOUCH_MARGIN = 12;

/**
 * The card under a point of the stage at this travel, nearest card first (they draw on top). The
 * focused card counts over its whole face; away from the focus a card is its icon with a margin
 * (the plate has faded by then). Faded-out cards do not take taps.
 */
export function deckHit(g: DeckGeometry, travel: number, point: Vec, slots: readonly number[]): DeckHit | null {
  const position = travel / g.slot;
  const ordered = [...slots].sort((a, b) => Math.abs(a - position) - Math.abs(b - position));
  for (const slot of ordered) {
    const offset = slot - position;
    const pose = deckPose(g, offset);
    if (pose.opacity < 0.12) continue;
    const icon = Math.max(22, (g.icon * pose.scale) / 2 + TOUCH_MARGIN);
    const halfW = icon + ((g.card.width * pose.scale * Math.cos(pose.rotateY * DEG)) / 2 - icon) * pose.glow;
    const halfH = icon + ((g.card.height * pose.scale * Math.cos(pose.rotateX * DEG)) / 2 - icon) * pose.glow;
    if (Math.abs(point.x - pose.x) <= halfW && Math.abs(point.y - pose.y) <= halfH) return {slot, offset};
  }
  return null;
}

/** Cards this close to the focus open on a tap; further ones turn to the focus first. */
export const DECK_LAUNCH_REACH = 1.5;

/**
 * Drawing order (z-index) of the card in `slot` while `centre` is the focused slot: the focus on top,
 * then the cards already passed (nearest first), then the cards still ahead (nearest first).
 *
 * The two sides never overlap each other where it shows (they are on opposite halves of the ring), so
 * one side may sit wholly above the other. That makes every card's value fixed for as long as it stays
 * on its side: when the focus moves on one card, only the two cards changing roles get a new value and
 * one view changes place, instead of the whole ring being re-sorted mid-spin.
 */
export function deckZ(slot: number, centre: number): number {
  if (slot === centre) return 3_000_000;
  return slot < centre ? 1_000_000 + slot : -slot;
}
