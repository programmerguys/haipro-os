import assert from 'node:assert/strict';
import {readFileSync, existsSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

// A TRIAL hot bundle is only marked COMMITTED once a React root reports its first frame
// (useHotBundleFirstFrame -> hotBundleCommitReady). A root that forgets the hook leaves the
// native watchdog waiting, so a surface opened alone (e.g. the live desktop) never commits its bundle.
const appDir = join(dirname(fileURLToPath(import.meta.url)), '..', '..');

function source(relative) {
  for (const ext of ['', '.tsx', '.ts']) {
    const path = join(appDir, relative + ext);
    if (existsSync(path)) return readFileSync(path, 'utf8');
  }
  throw new Error(`cannot resolve ${relative}`);
}

function registeredRoots() {
  const entry = source('index.ts');
  const imports = new Map([...entry.matchAll(/^import\s+(\w+)\s+from\s+'(\.\/[^']+)';$/gm)].map(m => [m[1], m[2]]));
  return [...entry.matchAll(/AppRegistry\.registerComponent\(\s*'(\w+)'\s*,\s*\(\)\s*=>\s*(\w+)\s*\)/g)].map(([, name, component]) => {
    const path = imports.get(component);
    assert.ok(path, `${name}: ${component} is not a default import in index.ts`);
    return {name, path};
  });
}

function assertReportsFirstFrame(label, text) {
  assert.match(text, /import\s*\{[^}]*\buseHotBundleFirstFrame\b[^}]*\}\s*from\s*'[^']*native\/hotBundle'/, `${label} must import useHotBundleFirstFrame`);
  assert.match(text, /^\s*useHotBundleFirstFrame\(\);/m, `${label} must call useHotBundleFirstFrame()`);
}

test('every AppRegistry root reports its first frame to the hot-bundle watchdog', () => {
  const roots = registeredRoots();
  // No `MinusOneFeed`: the -1 page is gone, the Agent is the router app (Taku, the standalone conversation Activity).
  assert.deepEqual(roots.map(r => r.name).sort(), ['LiveControlCenter', 'LiveHomeRoot', 'LiveLockCanvasRoot', 'LiveSysAppsRoot']);
  for (const {name, path} of roots) assertReportsFirstFrame(`${name} (${path})`, source(path));
});

test('the -1 page root is gone with the page', () => {
  assert.equal(existsSync(join(appDir, 'src', 'minusone')), false);
});

test('the expo-router app root reports its first frame', () => {
  assertReportsFirstFrame('app/_layout', source('src/app/_layout'));
});
