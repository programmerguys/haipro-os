#!/usr/bin/env node
/**
 * Cross-language fixture for `haipro.genui-ast/1`: the TypeScript compiler produces every frame, and
 * Kotlin's GenUiCrossLanguageTest must decode it, re-encode the same bytes, apply it and land on the
 * same tree (or refuse it with the same code). `npm test` fails when this file and the compiler drift.
 *
 *   node scripts/genui-ast-fixtures.mjs --write   # regenerate after an intentional protocol change
 */
import {Buffer} from 'node:buffer';
import {createHash, createPrivateKey, createPublicKey, sign} from 'node:crypto';
import {readFileSync, writeFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {compileFrame, snapshotOps} from '../src/genui/genuiAstCompiler.ts';
import {encodeFrame, treeToJson} from '../src/genui/genuiAstCodec.ts';
import {toHex, utf8Encode} from '../src/genui/genuiBytes.ts';

const here = dirname(fileURLToPath(import.meta.url));
export const FIXTURE_PATH = join(here, '../modules/taku-agent/android/src/test/resources/genui/cases.json');

/** Fixed test-only key (seed = 32 × 0x42) so signatures are deterministic; never trusted outside tests. */
const SEED = Buffer.alloc(32, 0x42);
const privateKey = createPrivateKey({key: Buffer.concat([Buffer.from('302e020100300506032b657004220420', 'hex'), SEED]), format: 'der', type: 'pkcs8'});
const spki = createPublicKey(privateKey).export({format: 'der', type: 'spki'});
export const testSigner = (signed) => ({
  keyId: new Uint8Array(createHash('sha256').update(spki).digest().subarray(0, 8)),
  signature: new Uint8Array(sign(null, Buffer.from(signed), privateKey)),
});

const node = (type, props = {}, children = []) => ({type, props, children});

/** A negative-one-screen weather + todo module: the typical L1 card. */
const card = () => ({
  root: 'card',
  nodes: {
    card: node('Column', {gap: 8, style: {background: '$surface.card', padding: '$space.md', radius: '$radius.lg'}}, ['head', 'temp', 'todo', 'div', 'foot']),
    head: node('Row', {align: 'center', gap: 6}, ['title', 'badge']),
    title: node('Text', {text: '今日天气 · 上海', variant: 'title', maxLines: 1}),
    badge: node('Badge', {text: 'LIVE', tone: '$tone.positive'}),
    temp: node('Metric', {label: '气温', value: 21, unit: '°C', delta: -1.5, tone: '$tone.neutral'}),
    todo: node('List', {gap: 4}, ['t1', 't2', 't3']),
    t1: node('Text', {text: '9:30 站会'}),
    t2: node('Text', {text: '14:00 评审 PR #123'}),
    t3: node('Text', {text: '18:00 健身 🏋️'}),
    div: node('Divider', {inset: 12}),
    foot: node('Box', {style: {padding: '$space.sm'}}, ['open']),
    open: node('Button', {label: '打开日程', variant: 'primary', on: {press: {action: 'open_url', params: {url: 'haipro://daily'}}}}),
  },
});

/** Desktop capsule: a progress pill. */
const capsule = (value, label) => ({
  root: 'cap',
  nodes: {
    cap: node('Row', {gap: 6, style: {height: 28, radius: '$radius.full'}}, ['ring', 'cap_text']),
    ring: node('Progress', label === undefined ? {value} : {value, label}),
    cap_text: node('Text', {text: '同步中'}),
  },
});

const edit = (tree, mutate) => {
  const copy = JSON.parse(JSON.stringify(tree));
  mutate(copy.nodes, copy);
  return copy;
};

export const CASES = [
  ['metric-value', card(), edit(card(), (n) => { n.temp.props.value = 22; })],
  ['text-unicode', card(), edit(card(), (n) => { n.title.props.text = '今日天气 · 北京 🌤'; })],
  ['style-token', card(), edit(card(), (n) => { n.badge.props.tone = '$tone.warning'; n.card.props.style.background = '$surface.raised'; })],
  ['float-and-negative', card(), edit(card(), (n) => { n.temp.props.delta = -0.25; n.temp.props.value = -3; })],
  ['insert-item', card(), edit(card(), (n) => { n.t4 = node('Text', {text: '20:00 读书'}); n.todo.children.push('t4'); })],
  ['remove-item', card(), edit(card(), (n) => { delete n.t2; n.todo.children = ['t1', 't3']; })],
  ['reorder-items', card(), edit(card(), (n) => { n.todo.children = ['t3', 't1', 't2']; })],
  ['type-change', card(), edit(card(), (n) => { n.badge = node('Text', {text: 'LIVE', tone: '$tone.positive'}); })],
  ['move-node', card(), edit(card(), (n) => { n.todo.children = ['t1', 't2']; n.head.children = ['title', 'badge', 't3']; })],
  ['action-binding', card(), edit(card(), (n) => { n.open.props.on.press.params.url = 'haipro://daily/today'; n.open.props.disabled = true; })],
  ['unset-prop', card(), edit(card(), (n) => { delete n.temp.props.delta; delete n.div.props.inset; })],
  ['capsule-progress', capsule(0.25, '25%'), capsule(0.5)],
  ['new-root', card(), capsule(0.75, '75%')],
  ['no-op', card(), card()],
];

const revision = 1;

function caseEntry([name, before, after]) {
  const snapshot = encodeFrame({base: 0, target: revision, ops: snapshotOps(before)});
  const patch = compileFrame(before, revision, after);
  return {
    name,
    before: treeToJson(before),
    after: treeToJson(after),
    snapshotHex: toHex(snapshot),
    patchHex: patch ? toHex(patch.bytes) : null,
    patchIsSnapshot: patch ? patch.snapshot : false,
    patchOps: patch ? patch.frame.ops.map((op) => op.op) : [],
  };
}

// ---- refusals ---------------------------------------------------------------------------------------

/** Hand-rolled body writer for frames the real encoder refuses to produce. */
function rawFrame({base = 0, target = 1, strings = [], body = [], flags = 0}) {
  const out = [0x48, 0x47, 1, flags];
  const varuint = (v) => { while (v >= 0x80) { out.push((v % 0x80) | 0x80); v = Math.floor(v / 0x80); } out.push(v); };
  varuint(base); varuint(target); varuint(strings.length);
  for (const text of strings) { const bytes = utf8Encode(text); varuint(bytes.length); out.push(...bytes); }
  out.push(...body);
  return Uint8Array.from(out);
}

const hexOf = (bytes) => toHex(bytes);
const flip = (bytes, at) => { const copy = bytes.slice(); copy[at] ^= 0x01; return copy; };

function decodeRefusals() {
  const valid = encodeFrame({base: 0, target: 1, ops: snapshotOps(card())});
  const plain = encodeFrame({base: 0, target: 1, ops: snapshotOps(card())}, {sha256: false});
  // strings: 0 = 'r'; ops: SET_ROOT r, UPSERT r Box {} []
  const okBody = [2, 1, 0, 2, 0, 1, 0, 0];
  // testId: 33 nested lists, one past the depth limit.
  const deepList = rawFrame({strings: ['r', 'testId'], body: [2, 1, 0, 2, 0, 1, 1, 1, ...Array(33).fill([7, 1]).flat(), 0, 0]});
  return [
    ['empty', new Uint8Array(0), 'TRUNCATED'],
    ['bad-magic', Uint8Array.from([0x48, 0x48, ...plain.subarray(2)]), 'BAD_MAGIC'],
    ['bad-version', Uint8Array.from([0x48, 0x47, 2, ...plain.subarray(3)]), 'BAD_VERSION'],
    ['bad-flags', Uint8Array.from([0x48, 0x47, 1, 0x80, ...plain.subarray(4)]), 'BAD_FLAGS'],
    ['sha-mismatch', flip(valid, 12), 'SHA_MISMATCH'],
    ['truncated', plain.subarray(0, plain.length - 3), 'TRUNCATED'],
    ['trailing-bytes', Uint8Array.from([...plain, 0]), 'TRAILING_BYTES'],
    ['overlong-varint', rawFrame({strings: ['r'], body: [0x82, 0x00, 1, 0, 2, 0, 1, 0, 0]}), 'NONCANONICAL'],
    ['varint-too-long', rawFrame({strings: ['r'], body: [0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x01]}), 'BAD_VARINT'],
    ['bad-ref', rawFrame({strings: ['r'], body: [1, 1, 5]}), 'BAD_REF'],
    ['bad-op', rawFrame({strings: ['r'], body: [1, 9, 0]}), 'BAD_OP'],
    ['bad-type', rawFrame({strings: ['r'], body: [1, 2, 0, 11, 0, 0]}), 'BAD_TYPE'],
    ['bad-value-tag', rawFrame({strings: ['r', 'testId'], body: [1, 2, 0, 1, 1, 1, 9, 0]}), 'BAD_VALUE'],
    ['bad-id', rawFrame({strings: ['bad id!'], body: [1, 1, 0]}), 'BAD_ID'],
    ['bad-utf8', Uint8Array.from([0x48, 0x47, 1, 0, 0, 1, 1, 2, 0xc3, 0x28, 0]), 'BAD_STRING'],
    ['unknown-prop', rawFrame({strings: ['r', 'onClick', 'x'], body: [1, 2, 0, 1, 1, 1, 6, 2, 0]}), 'UNKNOWN_PROP'],
    ['bad-prop-type', rawFrame({strings: ['r', 'text'], body: [1, 2, 0, 4, 1, 1, 2, 0]}), 'BAD_PROP'],
    ['bad-action', rawFrame({strings: ['r', 'on', 'press', 'action', 'eval(js)'], body: [1, 2, 0, 8, 1, 1, 8, 1, 2, 8, 1, 3, 6, 4, 0]}), 'BAD_ACTION'],
    ['unsorted-keys', rawFrame({strings: ['r', 'text', 'tone', 'a'], body: [1, 2, 0, 4, 2, 2, 6, 3, 1, 6, 3, 0]}), 'NONCANONICAL'],
    ['integral-float', rawFrame({strings: ['r', 'value'], body: [1, 2, 0, 5, 1, 1, 5, 0, 0, 0, 0, 0, 0, 0xf0, 0x3f, 0]}), 'NONCANONICAL'],
    ['value-too-deep', deepList, 'TOO_DEEP'],
    ['bad-revision', rawFrame({base: 3, target: 3, strings: ['r'], body: okBody}), 'BAD_REVISION'],
    // Stored as header + zero padding to `padTo` bytes (readers expand it) to keep the fixture small.
    ['too-large', plain.subarray(0, 4), 'TOO_LARGE', 256 * 1024 + 1],
  ].map(([name, bytes, code, padTo]) => ({name, frameHex: hexOf(bytes), code, ...(padTo ? {padTo} : {})}));
}

function chain(depth) {
  const nodes = {};
  for (let i = 0; i < depth; i += 1) nodes[`n${i}`] = node('Column', {}, i + 1 < depth ? [`n${i + 1}`] : []);
  return {root: 'n0', nodes};
}

/** Frames that decode fine but break a tree invariant; Kotlin applies `snapshotHex` first, then `frameHex`. */
function applyRefusals() {
  const base = card();
  const snapshot = toHex(encodeFrame({base: 0, target: 1, ops: snapshotOps(base)}));
  const frame = (ops, b = 1, t = 2) => toHex(encodeFrame({base: b, target: t, ops}));
  return [
    ['stale-base', frame([{op: 'PATCH_PROPS', id: 'temp', set: {value: 1}, unset: []}], 7, 8), 'STALE_BASE'],
    ['missing-node', frame([{op: 'PATCH_PROPS', id: 'ghost', set: {}, unset: ['text']}]), 'MISSING_NODE'],
    ['orphan', frame([{op: 'UPSERT_NODE', id: 'lost', type: 'Text', props: {text: 'x'}, children: []}]), 'ORPHAN'],
    ['multi-parent', frame([{op: 'REORDER_CHILDREN', id: 'head', children: ['title', 'badge', 't1']}]), 'MULTI_PARENT'],
    ['duplicate-child', frame([{op: 'REORDER_CHILDREN', id: 'todo', children: ['t1', 't1', 't2', 't3']}]), 'DUPLICATE_CHILD'],
    ['missing-child', frame([{op: 'REORDER_CHILDREN', id: 'todo', children: ['t1', 't2', 't3', 'nope']}]), 'MISSING_CHILD'],
    ['leaf-children', frame([{op: 'UPSERT_NODE', id: 'x', type: 'Text', props: {}, children: []}, {op: 'REORDER_CHILDREN', id: 'title', children: ['x']}]), 'LEAF_CHILDREN'],
    ['remove-root', frame([{op: 'REMOVE_NODE', id: 'card'}]), 'REMOVE_ROOT'],
    ['cycle', frame([{op: 'UPSERT_NODE', id: 'a', type: 'Box', props: {}, children: ['b']}, {op: 'UPSERT_NODE', id: 'b', type: 'Box', props: {}, children: ['a']}]), 'CYCLE'],
    ['set-root-not-first', frame([{op: 'PATCH_PROPS', id: 'temp', set: {value: 1}, unset: []}, {op: 'SET_ROOT', id: 'card'}]), 'BAD_OP'],
    ['no-root', toHex(encodeFrame({base: 0, target: 2, ops: [{op: 'SET_ROOT', id: 'missing'}]})), 'NO_ROOT'],
    ['patch-bad-prop', frame([{op: 'PATCH_PROPS', id: 'temp', set: {text: 'x'}, unset: []}]), 'UNKNOWN_PROP'],
    ['tree-too-deep', toHex(encodeFrame({base: 0, target: 2, ops: snapshotOps(chain(33))})), 'TOO_DEEP'],
    // Regression (QA P1-1): the root attached under a node and detached again within one frame.
    ['root-attach-detach-ok', frame([
      {op: 'UPSERT_NODE', id: 'x', type: 'Box', props: {}, children: []},
      {op: 'REORDER_CHILDREN', id: 'foot', children: ['open', 'x']},
      {op: 'REORDER_CHILDREN', id: 'x', children: ['card']},
      {op: 'REORDER_CHILDREN', id: 'x', children: []},
    ]), null],
    ['root-attach-detach-orphan', frame([
      {op: 'UPSERT_NODE', id: 'x', type: 'Box', props: {}, children: ['card']},
      {op: 'REORDER_CHILDREN', id: 'x', children: []},
    ]), 'ORPHAN'],
    ['child-attach-detach-orphan', frame([
      {op: 'UPSERT_NODE', id: 'y', type: 'Text', props: {text: 'y'}, children: []},
      {op: 'REORDER_CHILDREN', id: 'todo', children: ['t1', 't2', 't3', 'y']},
      {op: 'REORDER_CHILDREN', id: 'todo', children: ['t1', 't2', 't3']},
    ]), 'ORPHAN'],
    ['tree-max-depth-ok', toHex(encodeFrame({base: 0, target: 2, ops: snapshotOps(chain(32))})), null],
  ].map(([name, frameHex, code]) => ({name, snapshotHex: snapshot, frameHex, code}));
}

function signedCases() {
  const ops = snapshotOps(card());
  const signed = encodeFrame({base: 0, target: 1, ops}, {sign: testSigner});
  const tampered = signed.slice();
  tampered[signed.length - 1] ^= 0x01; // signature byte; SHA still matches
  return {
    spkiBase64: Buffer.from(spki).toString('base64'),
    signedHex: toHex(signed),
    tamperedHex: toHex(tampered),
    unsignedHex: toHex(encodeFrame({base: 0, target: 1, ops})),
  };
}

export function buildFixture() {
  return {
    schema: 'haipro.genui-ast-fixture/1',
    note: 'Generated by system/agent-app/scripts/genui-ast-fixtures.mjs; do not edit by hand.',
    cases: CASES.map(caseEntry),
    decodeRefusals: decodeRefusals(),
    applyRefusals: applyRefusals(),
    signed: signedCases(),
  };
}

export const fixtureText = () => `${JSON.stringify(buildFixture(), null, 1)}\n`;

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  if (process.argv.includes('--write')) {
    writeFileSync(FIXTURE_PATH, fixtureText());
    console.log(`wrote ${FIXTURE_PATH}`);
  } else {
    const same = readFileSync(FIXTURE_PATH, 'utf8') === fixtureText();
    console.log(same ? 'fixture up to date' : 'fixture is stale: run with --write');
    process.exitCode = same ? 0 : 1;
  }
}
