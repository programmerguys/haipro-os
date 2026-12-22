import test from 'node:test';
import assert from 'node:assert/strict';
import {compileNative,surfaces} from './live-mdx.mjs';
import ts from 'typescript';

test('home has no implicit clock, apps, background, card or toolbar',()=>{
  const result=compileNative('home','# 一页空白\n\n<Pressable onPress={props.openAllApps}><Ink>找应用</Ink></Pressable>');
  assert.match(result,/Desktop\.ownsCanvas = true/);
  assert.doesNotMatch(result,/Shortcut|Now|Wallpaper|Tile|全部应用/);
  assert.match(result,/weight="bold"/);
});

test('the author controls real app positions, not the document compiler',()=>{
  const dock='<Row>{props.apps.map(a=><props.Shortcut key={a.packageName} id={a.packageName}/>)}</Row>';
  const clock='<Now/>';
  for(const [a,b] of [[dock,clock],[clock,dock]]){
    const code=compileNative('home',[a,b].join('\n\n'));
    assert.equal(code.indexOf('<Row>')<code.indexOf('<Now'),a===dock);
    assert.ok(code.includes('props.apps.map'));
    assert.equal(ts.createSourceFile('Home.tsx',code,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX).parseDiagnostics.length,0);
  }
});

test('the same document compiles into different typed native surfaces',()=>{
  assert.equal(surfaces.length,7);
  for(const name of surfaces) {
    const code=compileNative(name,'## 测试\n\n使用 **中文**，含 \x60code\x60。\n\n- 条目\n- 记录');
    assert.match(code,/import type \{\w+Props\}/);
    assert.match(code,/fontWeight:"700"/);
    assert.doesNotMatch(code,/<div|<h2|<ul|<li|<strong/);
  }
});

test('keeps data and JavaScript intact, never runs authored code at compile time',()=>{
  const input="export const f=()=>{throw new Error('not invoked')}\n\n<Tile onPress={f}>\n\n# 测试\n\n</Tile>";
  const out=compileNative('home',input);
  assert.ok(out.includes('onPress={f}'));
  assert.ok(out.includes('throw new Error'));
  assert.throws(()=>compileNative('other',input),/MDX_TARGET/);
  assert.throws(()=>compileNative('home','<Row>'),/MDX_PARSE/);
  assert.throws(()=>compileNative('home','export default function Foo(){}\n\n# Test'),/MDX_CONTRACT/);
});

test('signed numeric labels remain text inside explicit text controls',()=>{
  for (const value of ['+','-','+ 30g','- 5 克','+ 2.5%','+ 15']) {
    const result=compileNative('home','<Ink>\n  '+value+'\n</Ink>');
    assert.ok(result.includes(JSON.stringify(value)),result);
    assert.doesNotMatch(result,/•|<Stack>/);
  }
  const list=compileNative('home','+ 7g\n+ 8g');
  assert.equal((list.match(/•/g)??[]).length,2);
  assert.match(compileNative('home','- 5 克'),/•/);
});
