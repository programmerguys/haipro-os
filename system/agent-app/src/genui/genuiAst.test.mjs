import assert from 'node:assert/strict';
import {Buffer} from 'node:buffer';
import {createHash, createPublicKey, verify} from 'node:crypto';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {GenUiAstRejected} from './genuiAstProtocol.ts';
import {canonicalJson, decodeFrame, encodeFrame, frameFromJson, frameToJson, treeFromJson, treeToJson} from './genuiAstCodec.ts';
import {compileFrame, diffOps, snapshotOps, treeFromSpec} from './genuiAstCompiler.ts';
import {applyFrame, createGenUiAstBridge} from './genuiAstPatch.ts';
import {fromHex, sha256, toBase64, toHex, utf8Decode, utf8Encode} from './genuiBytes.ts';
import {CASES, FIXTURE_PATH, fixtureText, testSigner} from '../../scripts/genui-ast-fixtures.mjs';

const fixture = JSON.parse(readFileSync(FIXTURE_PATH, 'utf8'));
const empty = {root: null, nodes: {}};
const sameTree = (a, b) => assert.equal(canonicalJson(treeToJson(a)), canonicalJson(treeToJson(b)));
const codeOf = (fn) => {
  try { fn(); } catch (error) { if (error instanceof GenUiAstRejected) return error.code; throw error; }
  return null;
};
const loadSnapshot = (hex) => applyFrame(empty, 0, decodeFrame(fromHex(hex)).frame);

test('the committed cross-language fixture matches the compiler byte for byte', () => {
  assert.equal(readFileSync(FIXTURE_PATH, 'utf8'), fixtureText(), 'run: node scripts/genui-ast-fixtures.mjs --write');
});

test('every frame round-trips: decode(encode(f)) == f and re-encoding gives the same bytes', () => {
  for (const entry of fixture.cases) {
    for (const hex of [entry.snapshotHex, entry.patchHex].filter(Boolean)) {
      const bytes = fromHex(hex);
      const {frame, hasSha} = decodeFrame(bytes);
      assert.equal(hasSha, true);
      assert.equal(toHex(encodeFrame(frame)), hex, entry.name);
      assert.equal(toHex(encodeFrame(frameFromJson(JSON.parse(JSON.stringify(frameToJson(frame)))))), hex, `${entry.name} via JSON`);
    }
  }
});

test('applying the compiled patch to the old tree yields exactly the new tree', () => {
  for (const [name, before, after] of CASES) {
    const start = loadSnapshot(toHex(encodeFrame({base: 0, target: 1, ops: snapshotOps(before)})));
    sameTree(start.tree, before);
    const compiled = compileFrame(before, 1, after);
    if (!compiled) { assert.equal(name, 'no-op'); continue; }
    const result = applyFrame(start.tree, start.revision, decodeFrame(compiled.bytes).frame);
    sameTree(result.tree, after);
    assert.equal(result.revision, 2, name);
  }
});

test('a single text / number / style edit compiles to one PATCH_PROPS of a few dozen bytes', () => {
  const byName = Object.fromEntries(fixture.cases.map((entry) => [entry.name, entry]));
  for (const name of ['metric-value', 'text-unicode', 'float-and-negative', 'capsule-progress']) {
    assert.deepEqual(byName[name].patchOps, ['PATCH_PROPS'], name);
    assert.ok(byName[name].patchHex.length / 2 < 100, `${name} is ${byName[name].patchHex.length / 2} bytes`);
    assert.ok(byName[name].patchHex.length < byName[name].snapshotHex.length / 4 || name === 'capsule-progress');
  }
  const [, before] = CASES[0];
  const ops = diffOps(before, {...before, nodes: {...before.nodes, temp: {...before.nodes.temp, props: {...before.nodes.temp.props, value: 99}}}});
  assert.deepEqual(ops, [{op: 'PATCH_PROPS', id: 'temp', set: {value: 99}, unset: []}]);
  assert.equal(byName['remove-item'].patchOps.join(), 'REMOVE_NODE', 'removing a child never re-sends its parent');
  assert.equal(byName['reorder-items'].patchOps.join(), 'REORDER_CHILDREN');
  assert.equal(byName['new-root'].patchIsSnapshot, true);
  assert.equal(byName['no-op'].patchHex, null);
});

/** Deterministic PRNG so failures reproduce. */
function rng(seed) {
  let s = seed >>> 0;
  return () => { s = (s * 1664525 + 1013904223) >>> 0; return s / 0x100000000; };
}

function mutate(tree, random) {
  const copy = JSON.parse(JSON.stringify(tree));
  const ids = Object.keys(copy.nodes);
  const pick = (list) => list[Math.floor(random() * list.length)];
  const containers = ids.filter((id) => ['Box', 'Row', 'Column', 'List'].includes(copy.nodes[id].type));
  const parentOf = (id) => ids.find((p) => copy.nodes[p].children.includes(id));
  const removeSubtree = (id) => { for (const c of copy.nodes[id]?.children ?? []) removeSubtree(c); delete copy.nodes[id]; };
  const kind = Math.floor(random() * 7);
  const target = pick(ids);
  if (kind === 0 && copy.nodes[target].type === 'Text') copy.nodes[target].props.text = `t${Math.floor(random() * 1e6)}`;
  else if (kind === 1) { const id = `n${Math.floor(random() * 1e9)}`; copy.nodes[id] = {type: 'Text', props: {text: id}, children: []}; copy.nodes[pick(containers)].children.push(id); }
  else if (kind === 2 && target !== copy.root) { const p = parentOf(target); copy.nodes[p].children = copy.nodes[p].children.filter((c) => c !== target); removeSubtree(target); }
  else if (kind === 3) { const c = copy.nodes[pick(containers)].children; c.reverse(); if (c.length > 2) c.push(c.shift()); }
  else if (kind === 4 && copy.nodes[target].type === 'Text') copy.nodes[target] = {type: 'Badge', props: {text: String(copy.nodes[target].props.text)}, children: []};
  else if (kind === 5 && target !== copy.root && !copy.nodes[target].children.length) {
    const p = parentOf(target), to = pick(containers);
    if (to !== target) { copy.nodes[p].children = copy.nodes[p].children.filter((c) => c !== target); copy.nodes[to].children.splice(Math.floor(random() * 3), 0, target); }
  } else if (kind === 6) { copy.nodes[copy.root].props.style = {background: `$surface.${Math.floor(random() * 5)}`}; }
  return copy;
}

test('random edit sequences: the native-equivalent engine always converges on the next tree', () => {
  const random = rng(20261209);
  let tree = CASES[0][1];
  let state = loadSnapshot(toHex(encodeFrame({base: 0, target: 1, ops: snapshotOps(tree)})));
  for (let step = 0; step < 2000; step += 1) {
    const next = mutate(tree, random);
    const compiled = compileFrame(tree, state.revision, next);
    if (compiled) {
      state = applyFrame(state.tree, state.revision, decodeFrame(compiled.bytes).frame);
      sameTree(state.tree, next);
    }
    tree = next;
  }
});

test('decode refusals: every malformed frame is refused with the shared reason code', () => {
  for (const entry of fixture.decodeRefusals) {
    const bytes = new Uint8Array(Math.max(entry.padTo ?? 0, entry.frameHex.length / 2));
    bytes.set(fromHex(entry.frameHex));
    assert.equal(codeOf(() => decodeFrame(bytes)), entry.code, entry.name);
  }
});

test('apply refusals: tree invariants (parents, cycles, depth ≤ 32, roots) hold atomically', () => {
  for (const entry of fixture.applyRefusals) {
    const start = loadSnapshot(entry.snapshotHex);
    const before = canonicalJson(treeToJson(start.tree));
    assert.equal(codeOf(() => applyFrame(start.tree, start.revision, decodeFrame(fromHex(entry.frameHex)).frame)), entry.code, entry.name);
    assert.equal(canonicalJson(treeToJson(start.tree)), before, `${entry.name} left the input tree untouched`);
  }
});

test('Ed25519 trailer: signed frames verify against the M1.1-style key id, tampering does not', () => {
  const {signedHex, tamperedHex, unsignedHex, spkiBase64} = fixture.signed;
  const spki = Buffer.from(spkiBase64, 'base64');
  const key = createPublicKey({key: spki, format: 'der', type: 'spki'});
  const good = decodeFrame(fromHex(signedHex));
  assert.equal(toHex(good.signature.keyId), createHash('sha256').update(spki).digest('hex').slice(0, 16));
  assert.equal(verify(null, good.signature.signed, key, good.signature.signature), true);
  const bad = decodeFrame(fromHex(tamperedHex));
  assert.equal(verify(null, bad.signature.signed, key, bad.signature.signature), false);
  assert.equal(decodeFrame(fromHex(unsignedHex)).signature, undefined);
  assert.equal(toHex(encodeFrame(decodeFrame(fromHex(signedHex)).frame, {sign: testSigner})), signedHex, 'Ed25519 is deterministic');
});

test('the encoder refuses what the decoder would refuse', () => {
  const ops = [{op: 'SET_ROOT', id: 'r'}, {op: 'UPSERT_NODE', id: 'r', type: 'Box', props: {}, children: []}];
  assert.equal(codeOf(() => encodeFrame({base: 0, target: 1, ops: [...ops.slice(0, 1), {...ops[1], props: {onClick: 'x'}}]})), 'UNKNOWN_PROP');
  assert.equal(codeOf(() => encodeFrame({base: 0, target: 1, ops: [{op: 'SET_ROOT', id: 'has space'}]})), 'BAD_ID');
  assert.equal(codeOf(() => encodeFrame({base: 2, target: 2, ops})), 'BAD_REVISION');
  assert.equal(codeOf(() => encodeFrame({base: 0, target: 1, ops: [ops[0], {...ops[1], type: 'Script'}]})), 'BAD_TYPE');
  assert.equal(codeOf(() => encodeFrame({base: 0, target: 1, ops: [ops[0], {op: 'UPSERT_NODE', id: 'r', type: 'Metric', props: {value: Infinity}, children: []}]})), 'BAD_PROP');
  const big = {op: 'UPSERT_NODE', id: 'r', type: 'Text', props: {text: 'x'.repeat(4000)}, children: []};
  const many = [ops[0], {...ops[1], type: 'Column', children: []}];
  for (let i = 0; i < 70; i += 1) { many.push({...big, id: `b${i}`, props: {text: `${i}`.padEnd(4000, 'y')}}); many[1].children.push(`b${i}`); }
  assert.equal(codeOf(() => encodeFrame({base: 0, target: 1, ops: many})), 'TOO_LARGE');
  let deep = null;
  for (let i = 0; i < 33; i += 1) deep = [deep];
  assert.equal(codeOf(() => encodeFrame({base: 0, target: 1, ops: [ops[0], {...ops[1], props: {style: null, testId: null, on: null}}, {op: 'PATCH_PROPS', id: 'r', set: {testId: deep}, unset: []}]})), 'TOO_DEEP');
});

test('tree JSON debug form round-trips and the json-render spec adapter maps `on` into props', () => {
  const [, tree] = CASES[0];
  sameTree(treeFromJson(JSON.parse(JSON.stringify(treeToJson(tree)))), tree);
  const spec = {root: 'b', elements: {b: {type: 'Button', props: {label: 'Go'}, on: {press: {action: 'open_url', params: {url: 'x'}}}}}};
  const converted = treeFromSpec(spec);
  assert.deepEqual(converted.nodes.b.props.on, {press: {action: 'open_url', params: {url: 'x'}}});
  assert.ok(compileFrame(empty, 0, converted).snapshot);
});

test('byte helpers: strict UTF-8, SHA-256 and base64 agree with Node', () => {
  for (const text of ['', 'abc', '今日天气', '🏋️ emoji', 'ü\u0000￿']) {
    const bytes = utf8Encode(text);
    assert.deepEqual(Buffer.from(bytes), Buffer.from(text, 'utf8'));
    assert.equal(utf8Decode(bytes, 0, bytes.length), text);
    assert.equal(toHex(sha256(bytes)), createHash('sha256').update(bytes).digest('hex'));
    assert.equal(toBase64(bytes), Buffer.from(bytes).toString('base64'));
  }
  const long = new Uint8Array(200_001).map((_, i) => i * 7);
  assert.equal(toHex(sha256(long)), createHash('sha256').update(long).digest('hex'));
  assert.equal(codeOf(() => utf8Encode('a\ud800b')), 'BAD_STRING');
  assert.equal(codeOf(() => utf8Decode(Uint8Array.from([0xc0, 0x80]), 0, 2)), 'BAD_STRING');
  assert.equal(codeOf(() => utf8Decode(Uint8Array.from([0xed, 0xa0, 0x80]), 0, 3)), 'BAD_STRING');
  assert.equal(codeOf(() => utf8Decode(Uint8Array.from([0xe4, 0xbb]), 0, 2)), 'BAD_STRING');
});

/** In-process stand-in for the Kotlin surface: same decode + engine, JSON results like the module. */
function fakeNative() {
  const surfaces = new Map();
  return {
    surfaces,
    genuiAstCommit(surfaceId, base64) {
      const state = surfaces.get(surfaceId) ?? {tree: empty, revision: 0};
      try {
        const next = applyFrame(state.tree, state.revision, decodeFrame(new Uint8Array(Buffer.from(base64, 'base64'))).frame);
        surfaces.set(surfaceId, next);
        return JSON.stringify({ok: true, revision: next.revision, commitUs: 1});
      } catch (error) {
        return JSON.stringify({ok: false, code: error.code ?? 'ERROR', revision: state.revision});
      }
    },
    genuiAstReset(surfaceId) { surfaces.delete(surfaceId); return '{"ok":true}'; },
  };
}

test('render bridge: snapshot first, patches after, resync after the native side lost its tree', () => {
  const native = fakeNative();
  const bridge = createGenUiAstBridge(native, 'minus-one/weather');
  const [, before, after] = CASES[0];
  const first = bridge.render(before);
  assert.equal(first.ok, true);
  assert.equal(first.snapshot, true);
  const second = bridge.render(after);
  assert.equal(second.ok, true);
  assert.equal(second.snapshot, false);
  assert.ok(second.bytes < 100);
  sameTree(native.surfaces.get('minus-one/weather').tree, after);
  assert.deepEqual(bridge.render(after), {ok: true, revision: 2, bytes: 0, snapshot: false});
  native.surfaces.delete('minus-one/weather'); // view recreated
  const third = bridge.render(before);
  assert.equal(third.ok, true);
  assert.equal(third.snapshot, true);
  sameTree(native.surfaces.get('minus-one/weather').tree, before);
  assert.equal(bridge.revision, 3);
});

test('render bridge: refused frames keep the last good tree; no native module means no-op', () => {
  assert.equal(createGenUiAstBridge(null, 's').render(CASES[0][1]), null);
  assert.equal(createGenUiAstBridge({}, 's').render(CASES[0][1]), null);
  const throwing = createGenUiAstBridge({genuiAstCommit: () => { throw new Error('gone'); }}, 's');
  assert.equal(throwing.render(CASES[0][1]).code, 'NATIVE_ERROR');
  assert.equal(throwing.revision, 0);
  const native = fakeNative();
  const bridge = createGenUiAstBridge(native, 's');
  bridge.render(CASES[0][1]);
  native.genuiAstCommit = () => JSON.stringify({ok: false, code: 'LEAF_CHILDREN'});
  assert.equal(bridge.render(CASES[0][2]).code, 'LEAF_CHILDREN');
  assert.equal(bridge.revision, 1);
  bridge.reset();
  assert.equal(native.surfaces.size, 0);
  assert.equal(bridge.revision, 0);
});

test('render bridge: the binary entry gets raw bytes without base64 or the redundant SHA trailer', () => {
  const native = fakeNative();
  const seen = [];
  native.genuiAstCommitBytes = (surfaceId, frame) => {
    assert.ok(frame instanceof Uint8Array, 'bytes, not a string');
    seen.push(decodeFrame(frame));
    return native.genuiAstCommit(surfaceId, Buffer.from(frame).toString('base64'));
  };
  const base64Calls = [];
  const legacy = native.genuiAstCommit;
  native.genuiAstCommit = (...args) => { base64Calls.push(args); return legacy(...args); };
  const bridge = createGenUiAstBridge(native, 'capsule/sync');
  const [, before, after] = CASES[0];
  assert.equal(bridge.render(before).ok, true);
  assert.equal(bridge.render(after).ok, true);
  assert.equal(seen.length, 2);
  assert.ok(seen.every((decoded) => decoded.hasSha === false), 'in-process frames skip the SHA-256 trailer');
  // base64Calls only holds the fake's internal re-entry from genuiAstCommitBytes, never the bridge's own call
  assert.equal(base64Calls.length, 2);
  sameTree(native.surfaces.get('capsule/sync').tree, after);
  // A frame without the trailer is 32 bytes shorter than the same frame with it.
  const withSha = compileFrame(before, 1, after);
  const withoutSha = compileFrame(before, 1, after, {sha256: false});
  assert.equal(withSha.bytes.length - withoutSha.bytes.length, 32);
});

test('render bridge: explicit sha256 / signer options and the legacy base64 entry keep the trailer', () => {
  const native = fakeNative();
  const frames = [];
  native.genuiAstCommitBytes = (surfaceId, frame) => { frames.push(decodeFrame(frame)); return native.genuiAstCommit(surfaceId, Buffer.from(frame).toString('base64')); };
  createGenUiAstBridge(native, 'a', {sha256: true}).render(CASES[0][1]);
  createGenUiAstBridge(native, 'b', {sign: testSigner}).render(CASES[0][1]);
  assert.deepEqual(frames.map((frame) => frame.hasSha), [true, true]);
  assert.ok(frames[1].signature, 'signed frames stay signed on the binary entry');
  const legacyOnly = fakeNative();
  const decoded = [];
  const commit = legacyOnly.genuiAstCommit;
  legacyOnly.genuiAstCommit = (surfaceId, base64) => { decoded.push(decodeFrame(new Uint8Array(Buffer.from(base64, 'base64')))); return commit(surfaceId, base64); };
  assert.equal(createGenUiAstBridge(legacyOnly, 'c').render(CASES[0][1]).ok, true);
  assert.equal(decoded[0].hasSha, true, 'an APK without the binary entry still gets the SHA trailer it requires');
});

test('render bridge: a throwing binary entry reports NATIVE_ERROR and keeps the last good tree', () => {
  const bridge = createGenUiAstBridge({genuiAstCommitBytes: () => { throw new Error('gone'); }}, 's');
  assert.equal(bridge.render(CASES[0][1]).code, 'NATIVE_ERROR');
  assert.equal(bridge.revision, 0);
});
