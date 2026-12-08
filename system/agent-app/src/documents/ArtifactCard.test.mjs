import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

const runtime = {openedArtifacts: []};
globalThis[Symbol.for('taku.artifact-card-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.artifact-card-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;

const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffect = () => {}, useRef = value => ({current: value}), useMemo = build => build(), useCallback = fn => fn;
    export const useState = initial => [typeof initial === 'function' ? initial() : initial, () => {}];
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable';
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['./DocumentPreviewContext', moduleUrl(`
    export const useDocumentPreview = () => ({
      openFile: () => {},
      openDocument: () => {},
      closeDocument: () => {},
      openArtifact: artifact => runtime.openedArtifacts.push(artifact),
    });
  `)],
]);

const root = new URL('../', import.meta.url).href;
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (mocks.has(specifier) && context.parentURL?.startsWith(root)) return {url: mocks.get(specifier), shortCircuit: true};
    if (context.parentURL?.startsWith(root) && specifier.startsWith('.') && !/\.[a-z]+$/i.test(specifier)) {
      for (const suffix of ['.tsx', '.ts', '/index.ts']) {
        const url = new URL(`${specifier}${suffix}`, context.parentURL);
        if (existsSync(url)) return {url: url.href, shortCircuit: true};
      }
    }
    if (mocks.has(specifier)) return {url: mocks.get(specifier), shortCircuit: true};
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url.startsWith('file:') && url.endsWith('.json')) {
      return {format: 'module', shortCircuit: true, source: `export default ${readFileSync(new URL(url), 'utf8')};`};
    }
    if (url.startsWith(root) && /\.tsx?$/.test(url)) {
      return {
        format: 'module',
        shortCircuit: true,
        source: ts.transpileModule(readFileSync(new URL(url), 'utf8'), {
          compilerOptions: {jsx: ts.JsxEmit.React, module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022},
        }).outputText,
      };
    }
    return nextLoad(url, context);
  },
});

const {ArtifactCard, ArtifactCardList} = await import('./ArtifactCard.tsx');
const {ArtifactInfoSection} = await import('./ArtifactInfoSection.tsx');
const {applyChatAppearance} = await import('../chat/chatTheme.ts');

function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.children);
}
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : ['Text', 'Fragment', 'View', 'Pressable'].includes(node.type) ? textOf(node.props.children) : '';
const byId = (tree, id) => [...walk(tree)].find(n => n.props?.testID === id);
const expand = (node, depth = 0) => {
  if (node == null || typeof node !== 'object' || depth > 12) return node;
  if (Array.isArray(node)) return node.map(child => expand(child, depth));
  if (typeof node.type === 'function') return expand(node.type(node.props), depth + 1);
  return {...node, props: {...node.props, children: expand(node.props?.children, depth)}};
};

const sampleArtifact = {
  artifactId: 'art_0123456789abcdef01234567',
  title: '架构迁移报告',
  summary: '梳理了 4 个模块的依赖关系与上线计划。',
  path: '/data/local/agentos/artifacts/files/art_0123456789abcdef01234567.md',
  mimeType: 'text/markdown',
  sizeBytes: 6144,
  nodeId: 'mac-mini',
  createdAt: 1765000001000,
};

test('ArtifactCard renders zh/en metadata and triggers useDocumentPreview().openArtifact on press', () => {
  runtime.openedArtifacts.length = 0;

  applyChatAppearance('dark');
  const zhTree = expand(ArtifactCard({artifact: sampleArtifact, language: 'zh'}));
  const card = byId(zhTree, `artifact-card-${sampleArtifact.artifactId}`);
  assert.ok(card, 'card root rendered');
  const zhText = textOf(card);
  assert.match(zhText, /架构迁移报告/);
  assert.match(zhText, /梳理了 4 个模块/);
  assert.match(zhText, /MD/);
  assert.match(zhText, /6\.0 KB/);
  assert.match(zhText, /mac-mini/);
  assert.match(zhText, /全屏阅读/);

  card.props.onPress();
  assert.equal(runtime.openedArtifacts.length, 1);
  assert.equal(runtime.openedArtifacts[0].artifactId, sampleArtifact.artifactId);

  applyChatAppearance('light');
  const customOpened = [];
  const enTree = expand(ArtifactCard({
    artifact: {...sampleArtifact, title: 'Migration Plan', summary: 'Four-phase rollout schedule.'},
    language: 'en',
    onPress: item => customOpened.push(item.artifactId),
  }));
  const enCard = byId(enTree, `artifact-card-${sampleArtifact.artifactId}`);
  const enText = textOf(enCard);
  assert.match(enText, /Migration Plan/);
  assert.match(enText, /Four-phase rollout schedule/);
  assert.match(enText, /Read/);
  enCard.props.onPress();
  assert.deepEqual(customOpened, [sampleArtifact.artifactId]);

  applyChatAppearance('dark');
});

test('ArtifactCardList renders multiple cards and returns null when empty', () => {
  assert.equal(ArtifactCardList({artifacts: [], language: 'zh'}), null);
  const tree = expand(ArtifactCardList({
    artifacts: [
      sampleArtifact,
      {artifactId: 'art_2', title: 'diff.patch', path: '/tmp/diff.patch', mimeType: 'text/x-diff', sizeBytes: 512},
    ],
    language: 'en',
    testID: 'turn-artifacts-block-1',
  }));
  assert.ok(byId(tree, 'turn-artifacts-block-1'));
  assert.ok(byId(tree, `artifact-card-${sampleArtifact.artifactId}`));
  assert.ok(byId(tree, 'artifact-card-art_2'));
});

test('ArtifactInfoSection renders empty state and populated rows with open callback', () => {
  const emptyZh = expand(ArtifactInfoSection({language: 'zh', artifacts: [], testIDPrefix: 'bot-settings-artifacts'}));
  assert.match(textOf(emptyZh), /文档与交付物/);
  assert.match(textOf(byId(emptyZh, 'bot-settings-artifacts-empty')), /暂无交付物文档/);

  const emptyEn = expand(ArtifactInfoSection({language: 'en', artifacts: [], testIDPrefix: 'all-tasks-artifacts'}));
  assert.match(textOf(emptyEn), /Documents & Artifacts/);
  assert.match(textOf(byId(emptyEn, 'all-tasks-artifacts-empty')), /No artifacts yet/);

  const opened = [];
  const populated = expand(ArtifactInfoSection({
    language: 'zh',
    artifacts: [sampleArtifact],
    onOpenArtifact: item => opened.push(item.artifactId),
    testIDPrefix: 'bot-settings-artifacts',
  }));
  const row = byId(populated, `bot-settings-artifacts-row-${sampleArtifact.artifactId}`);
  assert.ok(row, 'artifact row rendered');
  assert.match(textOf(row), /架构迁移报告/);
  assert.match(textOf(byId(populated, 'bot-settings-artifacts-count')), /共 1 份/);
  row.props.onPress();
  assert.deepEqual(opened, [sampleArtifact.artifactId]);
});

test('AgentChatScreen mounts ArtifactCardList in ReplyMessage and wires info sheet artifacts', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const replyStart = source.indexOf('\nfunction ReplyMessage(');
  assert.ok(replyStart >= 0, 'ReplyMessage exists');
  const replyEnd = source.indexOf('\nfunction ', replyStart + 1);
  const replyBody = source.slice(replyStart, replyEnd);
  assert.match(replyBody, /extractTurnArtifacts\(block\.activity\)/);
  assert.match(replyBody, /<ArtifactCardList\b/);
  assert.match(source, /loadArtifacts=\{isMainChat \? loadMainArtifacts : undefined\}/);
  assert.match(source, /loadArtifacts=\{loadBotArtifacts\}/);
});
