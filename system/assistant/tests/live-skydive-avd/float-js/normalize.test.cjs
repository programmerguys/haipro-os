'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {createRequire} = require('node:module');
const root = path.resolve(__dirname, '../../../../agent-app');
const load = createRequire(path.join(root, 'package.json'));
const ts = load('typescript');
const {normalize} = require('./normalize.cjs');

const imports = "import {useState} from 'react'; import {Text,View} from 'react-native';\n";
const page = body => imports + 'export function usePage(){' + body + '}';
const hook = `export function usePage(){
  const [n, set] = useState(2);
  const label = v => String(v);
  const next = (n + 1) % 4;
  const change = (v) => set(v);
  return {text: label(n) + label(next), change};
}`;
const preview = hook + '\n\n<View><Text includeFontPadding={false} style={{fontSize:18}}>{ui.text}</Text></View>';
const full = preview + '\n\n<View><Pressable onPress={()=>ui.change(3)}><Text>增加</Text></Pressable></View>';

test('completed prefixes and the final document keep identical hook text and actions', async () => {
  const {compileNative} = await import('../../../../agent-app/scripts/live-mdx.mjs');
  const check = load('./scripts/live-check-worker.cjs').createChecker(root);
  const lower = source => compileNative('home', source);
  const before = lower(full);
  const prefix = normalize(lower(preview), ts, 'Preview.tsx');
  const final = normalize(before, ts);
  assert.deepEqual(prefix.fixes, final.fixes);
  assert.equal(final.fixes.length, 3);
  const expected = hook.replace('v =>', '(v: number) =>').replace('(v) =>', '(v: number) =>');
  for (const result of [prefix, final]) {
    assert.ok(result.code.includes(expected));
    assert.match(result.code, /style=\{\{includeFontPadding: false, fontSize:18\}\}/);
    assert.deepEqual(normalize(result.code, ts), {code:result.code, fixes:[]});
  }
  const opts = {desktop:true, review:true};
  assert.match(check(before, opts), /TS7006/);
  assert.equal(check(final.code, opts), null);
  assert.match(check(normalize(lower(full.replace('change(3)', "change('bad')")), ts).code, opts), /TS2345/);
  assert.match(check(normalize(lower(full.replace('ui.text', 'ui.missing')), ts).code, opts), /TS2339/);
  assert.match(check(normalize(lower(full.replace('includeFontPadding={false}', 'includeFontPadding="false"')), ts).code, opts), /TS2322/);
});

test('local primitive arguments support named helpers without changing contextual callbacks', () => {
  const code = page(`
    const [ok, set] = useState(false);
    function format(text, enabled){return enabled ? text : ''}
    const flip = x => set(x);
    const out = format('try', ok);
    return {flip, out, list: [1].map(i => i + 1)};
  `);
  const result = normalize(code, ts);
  assert.equal(result.code, code.replace('text, enabled', 'text: string, enabled: boolean')
    .replace('x =>', '(x: boolean) =>'));
});

test('ambiguous, shadowed, nonprimitive or annotated inputs stay untouched', () => {
  for (const body of [
    "const f = x => x; return [f('a'), f(1)]",
    'const f = x => x; return [f(1), f(other)]',
    'const f = x => x; return [f(1), f(...unknown)]',
    'const f = x => x; return [f(1), f()]',
    'const f = x => x; return f({a:1})',
    'const f = x => x; return f',
    'const f = ({x}) => x; return f({x:1})',
    'const f = (x: string) => x; return f(1)',
    'const f = (x = false) => x; return f(1)',
    'const f = x => x; function other(f){return f(123)} return f',
    'const [n,set] = useState(1); const f = x => {const set = local; set(x)}; return f',
    'const [n,set] = useState(1); const f = x => [1].map(x=>set(x)); return f',
    'const useState = custom; const [n,set] = useState(false); const f = x => set(x); return f',
    'const [n,set] = useState<number|string>(1); const f = x => set(x); return f',
    "const [n,set] = useState(1); const f = x => set(x); return f('bad')",
    'const f = x => x; return f(1',
  ]) {
    const code = page(body);
    assert.deepEqual(normalize(code, ts), {code, fixes:[]}, body);
  }
});

test('only literal Text padding without a spread or conflicting style can move', () => {
  for (const expr of [
    '<View includeFontPadding={false}/>',
    '<Text includeFontPadding={ui.flag}/>',
    '<Text includeFontPadding={/* keep */ false}/>',
    '<Text includeFontPadding="true"/>',
    '<Text includeFontPadding style={style}/>',
    '<Text includeFontPadding style={[a,b]}/>',
    '<Text includeFontPadding style={{includeFontPadding:false}}/>',
    '<Text includeFontPadding style={{"includeFontPadding":false}}/>',
    '<Text includeFontPadding style={{[key]:true}}/>',
    '<Text includeFontPadding style={{...style}}/>',
    '<Text includeFontPadding {...rest}/>',
    '<Text includeFontPadding includeFontPadding={false}/>',
    'function Other(Text){return <Text includeFontPadding/>}',
  ]) {
    const code = imports + expr;
    assert.deepEqual(normalize(code, ts), {code, fixes:[]}, expr);
  }
  assert.equal(normalize(imports + '<Text includeFontPadding/>', ts).code,
    imports + '<Text style={{includeFontPadding: true}}/>');
});

const flags = `export function usePage(){
  const labels = ['a', 'b'];
  const [flags, update] = useState({a: true});
  const toggle = (key) => update(old => {
    const copy = {...old};
    if (copy[key]) delete copy[key]; else copy[key] = true;
    return copy;
  });
  return {labels, flags, toggle};
}

<View>{ui.labels.map(k => <Pressable key={k} onPress={()=>ui.toggle(k)}><Text>{ui.flags[k] ? k : '-'}</Text></Pressable>)}</View>`;
const lookup = `export function usePage(){
  const [choice, set] = useState('a');
  const table = {a: 1, b: 2};
  const count = table[choice];
  return {count, set};
}

<View>{['a','b'].map(k => <Pressable key={k} onPress={()=>ui.set(k)}><Text>{ui.count}</Text></Pressable>)}</View>`;

test('literal map keys keep strict indexed reads and identical emitted JavaScript', async () => {
  const {compileNative} = await import('../../../../agent-app/scripts/live-mdx.mjs');
  const check = load('./scripts/live-check-worker.cjs').createChecker(root);
  const opts = {desktop:true, review:true};
  const emit = code => ts.transpileModule(code, {fileName:'Widget.tsx', compilerOptions:{
    target:ts.ScriptTarget.ES2020, jsx:ts.JsxEmit.React, module:ts.ModuleKind.CommonJS,
  }}).outputText;
  for (const mdx of [flags, lookup]) {
    const before = compileNative('home', mdx);
    const result = normalize(before, ts);
    assert.match(check(before, opts), /TS7053|TS7006/);
    assert.match(result.code, mdx === flags ? /Partial<Record<\(typeof labels\)\[number\], boolean>>/ : /keyof typeof table/);
    assert.equal(check(result.code, opts), null);
    assert.equal(emit(result.code), emit(before));
    assert.deepEqual(normalize(result.code, ts), {code:result.code, fixes:[]});
    const wrong = result.code.replace(/ui\.(toggle|set)\(k\)/, "ui.$1('missing')");
    assert.match(check(wrong, opts), /TS2345/);
  }
});

test('unknown keys, mismatched setters and missing map evidence stay errors', async () => {
  const {compileNative} = await import('../../../../agent-app/scripts/live-mdx.mjs');
  for (const mdx of [
    flags.replace('a: true', 'c: true'),
    flags.replace('a: true', 'a: 1'),
    flags.replace('ui.toggle(k)', 'ui.toggle(other)'),
    flags.replace('ui.flags[k]', 'ui.flags[other]'),
    flags.replace('update(old', 'unrelated(old'),
    lookup.replace("['a','b']", "['a','c']"),
    lookup.replace("useState('a')", "useState('c')"),
    lookup.replace('ui.set(k)', 'ui.set(other)'),
    lookup.replace('b: 2', 'b: 2, c: 3'),
    lookup.replace('table[choice]', 'table[other]'),
  ]) {
    const code = compileNative('home', mdx);
    assert.deepEqual(normalize(code, ts), {code, fixes:[]}, mdx);
  }
});

test('state setters infer only nonempty, uniform primitive arrays',()=>{
  const raw=x=>page('const [v, set] = useState('+x+');const action=n=>set(n);return {v,action}');
  for(const [example,expected] of [['[true,false]','boolean'],['["x"]','string'],['[2,4]','number']]){
    const result=normalize(raw(example),ts);
    assert.ok(result.code.includes('(n: '+expected+'[])=>set(n)'));
    assert.deepEqual(normalize(result.code,ts).fixes,[]);
  }
  for(const unsupported of ['[]','[false,1]','[1,,2]','[...more]','[{id:1}]'])assert.deepEqual(normalize(raw(unsupported),ts).fixes,[]);
});
