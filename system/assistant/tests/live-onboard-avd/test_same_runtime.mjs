import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {sameRuntime} from './same_runtime.mjs';

const page = 'export default function Screen(props: {count: number}) {return <Text>{props.count + 1}</Text>}';

test('type annotations and literal narrowing erase to identical runtime code', () => {
  assert.equal(sameRuntime(page, page.replace(': {count: number}', '')), true);
  assert.equal(sameRuntime(page, page.replace(': {count: number}', ': {count: 0 | 1}')), true);
  const original = 'const values = [{key:"one"}]; export default () => <Text>{values[0].key}</Text>';
  const prepared = original.replace('[{key:"one"}]', '([{key:"one"}] as const)');
  assert.equal(sameRuntime(original, prepared), true);
});

test('different values, handlers, native elements and runtime conversion are rejected', () => {
  for (const change of [
    page.replace('+ 1', '+ 2'),
    page.replaceAll('Text', 'View'),
    page.replace('<Text>', '<Text onPress={() => save()}>'),
    page.replace('props.count', 'Number(props.count)'),
    'import "initialization";' + page,
  ]) assert.equal(sameRuntime(page, change), false);
});

test('compiler errors fail in either input, including identical erroneous programs', () => {
  const broken = page.replace('</Text>', '');
  assert.equal(sameRuntime(page, broken), false);
  assert.equal(sameRuntime(broken, page), false);
  assert.equal(sameRuntime(broken, broken), false);
  assert.equal(sameRuntime('const value = ;', 'const value = ;'), false);
});

test('empty, type-only and malformed payloads cannot be mistaken for verified code', () => {
  for (const source of [null, undefined, 5, {}, '', '  ', '// blank', 'type Item = number;', 'export {};']) {
    assert.equal(sameRuntime(source, source), false);
  }
});

test('CLI writes only the exact verdict and never executes TSX', () => {
  const script = fileURLToPath(new URL('./same_runtime.mjs', import.meta.url));
  const body = 'process.stdout.write("should-not-appear"); throw new Error("never execute"); ' + page;
  for (const [input, expected] of [
    [JSON.stringify({original: body, prepared: body.replace(': {count: number}', '')}), 'same'],
    [JSON.stringify({original: body, prepared: body.replace('+ 1', '+ 3')}), 'different'],
    [JSON.stringify({original: page}), 'different'],
    ['{', 'different'],
  ]) {
    const result = spawnSync(process.execPath, [script], {input, encoding: 'utf8'});
    assert.equal(result.status, 0);
    assert.equal(result.stderr, '');
    assert.equal(result.stdout, expected);
  }
});
