// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {overlapInspection,reviewDesktop} from './live-desktop-session.mjs';

test('preflight overlaps an active device read and waits for the snapshot',async()=>{
  let release;
  const inspect = new Promise(resolve=>{release=resolve;});
  const states=[];
  const p=overlapInspection(inspect,()=>states.push('checked')).then(v=>states.push(v));
  await Promise.resolve();
  assert.deepEqual(states,['checked']);
  release('inspected');
  await p;
  assert.deepEqual(states,['checked','inspected']);
});

test('device errors are not hidden by a concurrent rejection',async()=>{
  const p=overlapInspection(Promise.reject(new Error('stale-device')),()=>{throw Error('preflight');});
  await assert.rejects(p,/stale-device/);
});

test('a failed source check does not let an in-flight read outlive its writer lock',async()=>{
  let finished=false;
  const read=new Promise(resolve=>setTimeout(()=>{finished=true;resolve();},20));
  await assert.rejects(overlapInspection(read,()=>{throw Error('preflight');}),/preflight/);
  assert.ok(finished);
});

test('isolated review checks the exact draft and reports prepared source only on success',()=>{
  const valid=reviewDesktop((src,opts)=>{
    assert.equal(opts.desktop,true);assert.equal(opts.review,true);
    assert.equal(src,'draft');opts.prepared('fixed');return null;
  },'draft',3);
  assert.deepEqual(valid,{id:3,ok:true,issue:'',prepared:'fixed'});
  assert.deepEqual(reviewDesktop((_,opts)=>{opts.prepared('bad');return 'fail';},'bad',4),
    {id:4,ok:false,issue:'fail'});
  assert.throws(()=>reviewDesktop(()=>null,'oops',0),/bad-review/);
  assert.throws(()=>reviewDesktop(()=>undefined,'oops',1),/bad-review-result/);
});
