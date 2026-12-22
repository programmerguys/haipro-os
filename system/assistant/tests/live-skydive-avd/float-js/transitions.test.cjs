'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const fs=require('node:fs'),path=require('node:path');
const ts=require('node:module').createRequire(path.resolve(__dirname,'../../../../agent-app/package.json'))('typescript');
const code=fs.readFileSync(path.resolve(__dirname,'transitions.js'),'utf8');
const api={};
require('node:vm').compileFunction(ts.transpileModule(code,{compilerOptions:{module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2020}}).outputText,['exports'])(api);
const {move,history,quantities,adjust,money,priceOf}=api;

test('multi undo, redo, branch, reset, and a no-op after undo',()=>{
 let s=history(12);
 for (const value of [17,22,27])s=move(s,{type:'set',value});
 const undo=()=>s=move(s,{type:'undo'}), redo=()=>s=move(s,{type:'redo'});
 assert.equal(undo().value,22);assert.equal(undo().value,17);
 assert.equal(redo().value,22);
 assert.equal(move(s,{type:'set',value:22}),s);
 assert.equal(redo().value,27);
 undo();undo();s=move(s,{type:'set',value:15});
 assert.equal(redo().value,15);
 assert.equal(undo().value,17);
 assert.deepEqual(move(s,{type:'reset',value:12}),history(12));
});
test('shared capacity, independent changes, and cent-based arithmetic',()=>{
 const items=[{label:'A',price:1.25,initial:2},{label:'B',price:0.1,initial:1},{label:'C',price:2}];
 const zero=quantities(items,4);
 assert.deepEqual(zero,[2,1,0]);assert.equal(adjust(zero,2,-1,4),zero);
 const more=adjust(zero,1,1,4);
 assert.deepEqual(more,[2,2,0]);assert.equal(adjust(more,0,1,4),more);
 assert.equal(money(more.reduce((v,n,i)=>v+n*priceOf(items[i]),0)),'2.70');
 assert.deepEqual(adjust(adjust(more,0,-1,4),2,1,4),[1,2,1]);
 assert.deepEqual(quantities(items,1),[1,0,0]);
 assert.deepEqual(zero,[2,1,0]);
});

test('completion uses the displayed denominator even when editing starts above zero',()=>{
 assert.equal(api.completion(30,75),.4);
 assert.equal(api.completion(0,0),0);
 assert.equal(api.completion(109,100),1);
});
