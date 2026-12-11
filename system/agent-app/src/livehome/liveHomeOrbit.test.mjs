import assert from 'node:assert/strict';
import test from 'node:test';
import {
  DECK_DECELERATION, DECK_LAUNCH_REACH, DECK_MAX_COAST, DECK_MIN_FLING, RING_PLACES,
  appAt, deckAngle, deckGeometry, deckHit, deckPose, deckRelease, deckSamples, deckTracks, deckWindow, deckZ, dragTravel, nearestSlot,
} from './liveHomeOrbit.ts';

// A Pixel 9's stage: the page is 412 dp wide (30 of them the letter rail) and the deck gets about 436 dp of height.
const STAGE = [382, 436];
const many = deckGeometry(...STAGE, 64);
const close = (a, b, tolerance = 1e-6) => Math.abs(a - b) <= tolerance;

test('the focused card is drawn 1:1, flat, opaque, exactly at the focus', () => {
  const pose = deckPose(many, 0);
  assert.equal(pose.x, many.focus.x);
  assert.equal(pose.y, many.focus.y);
  assert.equal(pose.scale, 1, 'laid out at focus size: the hero is never an upscaled bitmap');
  assert.ok(close(pose.rotateX, 0) && close(pose.rotateY, 0));
  assert.equal(pose.opacity, 1);
  assert.equal(pose.glow, 1);
  assert.ok(many.icon <= 60, 'the icon stays within what 48 dp artwork takes');
});

test('cards shrink with depth, turn away round the ring, and face the viewer again at the far point', () => {
  let last = Infinity;
  for (let offset = 0; offset <= many.reach; offset += 0.25) {
    const pose = deckPose(many, offset);
    assert.ok(pose.scale <= last + 1e-9, `scale never grows going away from the focus (offset ${offset})`);
    last = pose.scale;
  }
  const side = deckPose(many, 2), far = deckPose(many, many.reach);
  assert.ok(Math.hypot(side.rotateX, side.rotateY) > 30, 'a card at the ring side is clearly turned');
  assert.ok(close(far.rotateX, 0, 1e-6) && close(far.rotateY, 0, 1e-6), 'flat again at the far point');
  assert.ok(far.scale < 0.6 && far.scale > 0.35);
  // Cards not reached yet sit further along the track (down and right); passed ones the other way.
  const ahead = deckPose(many, 1), behind = deckPose(many, -1);
  const along = pose => (pose.x - many.focus.x) * many.tangent.x + (pose.y - many.focus.y) * many.tangent.y;
  assert.ok(along(ahead) > 0 && along(behind) < 0);
  assert.ok(close(along(ahead), -along(behind)), 'the two sides mirror each other');
  assert.ok(ahead.y > many.focus.y, 'the next card comes from below, so swiping up brings it');
});

test('the ring closes: ±reach is one and the same far point', () => {
  for (const count of [1, 2, 3, 5, 8, RING_PLACES, 64]) {
    const g = deckGeometry(...STAGE, count);
    assert.ok(close(deckAngle(g, g.reach), Math.PI) && close(deckAngle(g, -g.reach), -Math.PI), `count ${count}`);
    const a = deckPose(g, g.reach), b = deckPose(g, -g.reach);
    assert.ok(close(a.x, b.x) && close(a.y, b.y) && close(a.scale, b.scale), `count ${count}: a card leaving one end arrives at the other in place`);
    assert.equal(g.places, Math.min(count, RING_PLACES));
    assert.equal(g.seam, count > RING_PLACES);
    assert.ok(g.slot >= 72 && Number.isFinite(g.slot));
  }
});

test('more apps than places: cards are gone before the far point, where they change hands', () => {
  assert.equal(deckPose(many, many.reach).opacity, 0);
  assert.equal(deckPose(many, many.reach - 0.25).opacity, 0, 'already gone a little before it');
  assert.ok(deckPose(many, 3).opacity > 0.5, 'still clearly there round the side');
  const few = deckGeometry(...STAGE, 8);
  assert.ok(deckPose(few, few.reach).opacity > 0.5, 'a ring that holds every app shows its far card');
});

test('the whole ring, icons included, stays inside the stage', () => {
  for (const [width, height] of [STAGE, [330, 380], [570, 520], [382, 300]]) {
    const g = deckGeometry(width, height, 64);
    for (let offset = -g.reach; offset <= g.reach; offset += 0.125) {
      const pose = deckPose(g, offset);
      const half = (g.icon * pose.scale) / 2;
      assert.ok(pose.x - half >= -1 && pose.x + half <= width + 1 && pose.y - half >= -1 && pose.y + half <= height + 1,
        `${width}×${height} offset ${offset}: (${pose.x.toFixed(1)}, ${pose.y.toFixed(1)}) ± ${half.toFixed(1)}`);
    }
    const hero = deckPose(g, 0);
    assert.ok(hero.x - g.card.width / 2 >= 0 && hero.x + g.card.width / 2 <= width, `${width}×${height}: the focused card fits across`);
    assert.ok(hero.y - g.card.height / 2 >= 0 && hero.y + g.card.height / 2 <= height, `${width}×${height}: the focused card fits down`);
  }
});

test('the focused card stands clear of its neighbours: their icons are never under it at rest', () => {
  for (const count of [5, 8, 12, 64]) {
    const g = deckGeometry(...STAGE, count);
    for (const offset of [-1, 1]) {
      const pose = deckPose(g, offset);
      const half = (g.icon * pose.scale) / 2;
      const clearX = Math.abs(pose.x - g.focus.x) - half >= g.card.width / 2;
      const clearY = Math.abs(pose.y - g.focus.y) - half >= g.card.height / 2;
      assert.ok(clearX || clearY, `count ${count}, offset ${offset}`);
    }
  }
});

test('interpolation tables: ascending travel, the card passes through its focus pose, samples are dense where it moves fast', () => {
  const slot = 7;
  const tracks = deckTracks(many, slot);
  const size = tracks.inputRange.length;
  for (const key of ['translateX', 'translateY', 'scale', 'rotateX', 'rotateY', 'opacity', 'glow', 'sheen']) assert.equal(tracks[key].length, size, key);
  assert.ok(tracks.inputRange.every((value, i, all) => i === 0 || value > all[i - 1]), 'the native driver needs a strictly ascending input range');
  assert.equal(tracks.inputRange[0], (slot - many.reach) * many.slot);
  assert.equal(tracks.inputRange.at(-1), (slot + many.reach) * many.slot);
  const at = tracks.inputRange.indexOf(slot * many.slot);
  assert.ok(at > 0, 'the focus itself is a sample');
  assert.equal(tracks.translateX[at], 0);
  assert.equal(tracks.translateY[at], 0);
  assert.equal(tracks.scale[at], 1);
  assert.equal(tracks.rotateX[at], '0deg');
  assert.equal(tracks.glow[at], 1);
  assert.ok(tracks.rotateY.every(value => /^-?\d+(\.\d+)?deg$/.test(value)));
  // No card jumps: between two samples it moves a few dp at most, even where the ring parts round the focus.
  for (let i = 1; i < size; i++) {
    const step = Math.hypot(tracks.translateX[i] - tracks.translateX[i - 1], tracks.translateY[i] - tracks.translateY[i - 1]);
    assert.ok(step <= 26, `sample ${i}: ${step.toFixed(1)} dp between samples`);
  }
  const offsets = deckSamples(many);
  for (const must of [many.reach, 1, 0.5, 0, -0.5, -1, -many.reach]) assert.ok(offsets.includes(must), `sampled at ${must}`);
  assert.ok(offsets.length < 140, 'and not more samples than that needs');
  // A single app on the ring goes all the way round in one slot: still sampled finely.
  assert.ok(deckSamples(deckGeometry(...STAGE, 1)).length >= 30);
});

test('slots run on without end; no app is mounted twice', () => {
  assert.equal(appAt(0, 5), 0);
  assert.equal(appAt(7, 5), 2);
  assert.equal(appAt(-1, 5), 4);
  assert.equal(appAt(-11, 5), 4);
  assert.equal(appAt(3, 0), -1);
  assert.deepEqual(deckWindow(100, many, 64), [94, 95, 96, 97, 98, 99, 100, 101, 102, 103, 104, 105, 106]);
  for (const count of [1, 2, 3, 4, 5, 11, 12, 13]) {
    const g = deckGeometry(...STAGE, count);
    for (const centre of [0, 3, -4, 50]) {
      const slots = deckWindow(centre, g, count);
      const apps = slots.map(slot => appAt(slot, count));
      assert.equal(new Set(apps).size, apps.length, `count ${count}, centre ${centre}: ${apps}`);
      assert.ok(slots.includes(centre));
      assert.equal(slots.length, Math.min(count, RING_PLACES + 1));
    }
  }
  assert.deepEqual(deckWindow(0, many, 0), []);
});

test('jumping to an app takes the short way round', () => {
  assert.equal(nearestSlot(0, 3, 10), 3);
  assert.equal(nearestSlot(0, 8, 10), -2, 'two back, not eight on');
  assert.equal(nearestSlot(27, 1, 10), 31);
  assert.equal(nearestSlot(-3.2, 9, 10), -1);
  assert.equal(nearestSlot(4.4, 4, 10), 4);
  assert.equal(nearestSlot(2, 0, 0), 2);
});

test('a drag: up or left advances, down or right goes back, and a plain sideways swipe still turns the ring', () => {
  assert.ok(dragTravel(many, 0, -100) > 80, 'up: nearly 1:1 along the steep track');
  assert.ok(dragTravel(many, 0, 100) < -80);
  assert.ok(dragTravel(many, -100, 0) >= 62, 'left counts for at least 0.62 of its length');
  assert.ok(dragTravel(many, 100, 0) <= -62);
  assert.equal(dragTravel(many, 0, 0), 0);
  // Along the track itself (down-right is back, up-left is on) the two parts add up.
  assert.ok(dragTravel(many, -40, -80) > dragTravel(many, 0, -80));
});

test('a release: slow settles on the nearest card, a fling coasts to a card and its decay ends exactly there', () => {
  const g = many, slot = g.slot;
  assert.deepEqual(deckRelease(g, 3.3 * slot, 0), {rest: 3 * slot, coast: false, velocity: 0});
  assert.deepEqual(deckRelease(g, 3.6 * slot, DECK_MIN_FLING / 2), {rest: 4 * slot, coast: false, velocity: 0});
  assert.equal(deckRelease(g, 0, Number.NaN).coast, false);
  for (const velocity of [0.4, 1.2, -2.5, 4]) {
    const from = 10.2 * slot;
    const release = deckRelease(g, from, velocity);
    assert.equal(release.coast, true);
    assert.ok(close(release.rest / slot, Math.round(release.rest / slot)), 'rests on a card');
    assert.equal(Math.sign(release.rest - from), Math.sign(velocity), 'in the direction it was thrown');
    // React Native's decay runs to from + v / (1 - deceleration): with the adjusted launch speed that is the card.
    assert.ok(close(from + release.velocity / (1 - DECK_DECELERATION), release.rest, 1e-6));
    assert.ok(Math.abs(release.velocity - velocity) <= (slot / 2) * (1 - DECK_DECELERATION) + 1e-9 || Math.abs(velocity) / (1 - DECK_DECELERATION) > DECK_MAX_COAST * slot,
      'the launch speed moves by at most half a card of coast');
  }
  assert.ok(Math.abs(deckRelease(g, 0, 50).rest) <= DECK_MAX_COAST * slot, 'however hard the throw');
  // A decisive flick from just short of half way still moves on a card instead of springing back.
  const flick = deckRelease(g, 2 * slot + 4, 0.16);
  assert.equal(flick.rest, 3 * slot);
});

test('a tap finds the card under it: the focus over its whole face, others on their icons, nothing in empty space', () => {
  const g = many, centre = 20, travel = centre * g.slot, slots = deckWindow(centre, g, 64);
  assert.deepEqual(deckHit(g, travel, g.focus, slots), {slot: centre, offset: 0});
  // The corner of the focused card belongs to it.
  assert.equal(deckHit(g, travel, {x: g.focus.x - g.card.width / 2 + 6, y: g.focus.y + g.card.height / 2 - 6}, slots)?.slot, centre);
  for (const offset of [-2, -1, 1, 2, 3]) {
    const pose = deckPose(g, offset);
    const hit = deckHit(g, travel, {x: pose.x, y: pose.y}, slots);
    assert.equal(hit?.slot, centre + offset, `offset ${offset}`);
    assert.ok(close(hit.offset, offset));
  }
  // The far point: faded out, so it takes no tap.
  const far = deckPose(g, g.reach);
  assert.equal(deckHit(g, travel, {x: far.x, y: far.y}, slots), null);
  // The middle of the ring is empty space.
  const hollow = {x: g.focus.x + g.normal.x * g.radius * g.tilt, y: g.focus.y + g.normal.y * g.radius * g.tilt};
  assert.equal(deckHit(g, travel, hollow, slots), null);
  // Mid-turn the cards are found where they are now: the one leaving the focus, and the one arriving.
  const leaving = deckPose(g, -0.4), arriving = deckPose(g, 0.6);
  assert.equal(deckHit(g, travel + 0.4 * g.slot, {x: leaving.x, y: leaving.y}, slots)?.slot, centre);
  assert.equal(deckHit(g, travel + 0.4 * g.slot, {x: arriving.x, y: arriving.y}, slots)?.slot, centre + 1);
  assert.ok(DECK_LAUNCH_REACH >= 1 && DECK_LAUNCH_REACH < 2, 'the focus and its two neighbours open on a tap');
});

test('drawing order: focus on top, each side nearest first, and one step re-orders only the two cards changing roles', () => {
  const centre = 10, slots = deckWindow(centre, many, 64);
  const z = slots.map(slot => deckZ(slot, centre));
  assert.equal(Math.max(...z), deckZ(centre, centre));
  for (let slot = centre + 1; slot < slots.at(-1); slot++) assert.ok(deckZ(slot, centre) > deckZ(slot + 1, centre), 'ahead: nearer above further');
  for (let slot = centre - 1; slot > slots[0]; slot--) assert.ok(deckZ(slot, centre) > deckZ(slot - 1, centre), 'passed: nearer above further');
  assert.ok(Math.min(...slots.filter(slot => slot < centre).map(slot => deckZ(slot, centre))) > Math.max(...slots.filter(slot => slot > centre).map(slot => deckZ(slot, centre))),
    'one side wholly above the other');
  const changed = slots.filter(slot => deckZ(slot, centre) !== deckZ(slot, centre + 1));
  assert.deepEqual(changed, [centre, centre + 1], 'a step forward');
  assert.deepEqual(slots.filter(slot => deckZ(slot, centre) !== deckZ(slot, centre - 1)), [centre - 1, centre], 'a step back');
  for (const far of [-40000, 0, 40000]) assert.ok(deckZ(far - 1, far) > deckZ(far + 1, far), 'far from slot zero too');
});

test('a stage with no size yet still gives a finite deck', () => {
  for (const g of [deckGeometry(0, 0, 3), deckGeometry(Number.NaN, -5, 0)]) {
    for (const value of [g.radius, g.slot, g.focus.x, g.focus.y, g.card.width, g.reach, g.focal]) assert.ok(Number.isFinite(value));
    assert.ok(g.radius >= 96);
  }
});
