// SPDX-License-Identifier: Apache-2.0
/** Long-running development worker for one signed LiveOS QA snapshot. JSON lines on stdin/stdout. */
import fs from 'node:fs';
import path from 'node:path';
import readline from 'node:readline';
import {performance} from 'node:perf_hooks';
import {fileURLToPath} from 'node:url';
import {activeCommit, Device, pushOnce, openOverlaySigner} from './live-hotpush.mjs';
import {createDesktopBuilder, KEY, sealSourceGraph} from './live-desktop-builder.cjs';
import {build} from './build-split-hbc.cjs';
import {createChecker} from './live-check-worker.cjs';

const root=path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const read=file=>fs.readFileSync(file,'utf8');
const page=path.join(root,KEY);
const emit=result=>process.stdout.write(JSON.stringify(result)+'\n');

// The read-only ADB process is started before the CPU-bound TS check. Never
// let either failure release the writer lock while the other is still running.
export async function overlapInspection(read,check) {
  const [device,source]=await Promise.allSettled([read,Promise.resolve().then(check)]);
  if(device.status==='rejected')throw device.reason;
  if(source.status==='rejected')throw source.reason;
  return device.value;
}

// This operation has no route to build/sign/deliver. The caller may throw
// away a superseded draft immediately after reviewing it.
export function reviewDesktop(check,source,id) {
  if (!Number.isSafeInteger(id)||id<1||typeof source!=='string')throw Error('bad-review');
  let prepared;
  const issue=check(source,{desktop:true, review:true, prepared:s=>{prepared=s;}});
  if (issue===null)return {id,ok:true,issue:'',prepared};
  if (typeof issue!=='string'||!issue)throw Error('bad-review-result');
  return {id,ok:false,issue};
}

export async function setup({work,device,key,serial,avd}) {
  const start=performance.now();
  const state=JSON.parse(read(path.join(work,'state.json')));
  if (!state.baseBuildId || state.serial!==serial) throw new Error('no matching QA base');
  let currentId=state.lastBuildId;
  const inspect=(onRead=null)=>{
    if (device.adb(['emu','avd','name']).stdout.split(/\r?\n/)[0]!==avd) throw new Error('unexpected-avd');
    const cmd='set -e; test "$(getprop ro.kernel.qemu)" = 1; test "$(settings get secure taku_onboarding_test_mode)" = 1; ' +
      'test "$(am get-current-user)" = 0; dumpsys window | grep mCurrentFocus | grep -q org.agentos.agent.home.HomeActivity; ' +
      'pidof org.agentos.agent; date +"%m-%d %H:%M:%S.000"; cat /data/data/org.agentos.agent/files/hot_slots/active_slot.json';
    if (!onRead) return parseSnapshot(device.rootShell(cmd).stdout);
    return overlapInspection(device.inspectShell(cmd),onRead).then(parseSnapshot);
  };
  const parseSnapshot=raw=>{
    const [pid,mark,...json]=raw.trim().split(/\r?\n/);
    const slot=JSON.parse(json.join('\n'));
    if(!/^\d+$/.test(pid)||!currentId||slot.launch?.buildId!==currentId||slot.status!=='COMMITTED'||slot.pending!=null){
      throw new Error('stale-device');
    }
    return {slot,pid,mark,screen:'Foreground'};
  };
  inspect();
  const orig=read(page);
  const check=createChecker(root);
  if (check(orig)) throw new Error('initial source rejected');
  const baseDir=path.join(work,'base-build');
  const seedDir=fs.mkdtempSync(path.join(work,'desktop-'));
  let builder,signer;
  const close=async()=>{try {await signer?.close();} finally {fs.rmSync(seedDir,{recursive:true,force:true});}};
  try {
    const verifySeed=sealSourceGraph(root);
    const info=build({entry:'index.ts',overlayFrom:baseDir,out:seedDir});
    verifySeed();
    if(info.mode!=='overlay'||orig!==read(page))throw new Error('new base required');
    builder=createDesktopBuilder({appRoot:root,baseDir,seedDir});
    builder.build(orig); // Compile the unmodified starting point once, never a future request.
    signer=await openOverlaySigner(work,key);
  } catch(err) {await close();throw err;}
  let expected=orig;
  let eligible=true;
  let uncertain=false;
  async function run(code) {
    if(uncertain)throw new Error('reconcile-required');
    if(typeof code!=='string'||!code.trim()||code===expected)throw new Error('empty-or-unchanged');
    if(read(page)!==expected)throw new Error('source-changed');
    const t=performance.now();
    let issue=null,checkMs;
    const preflight=()=>{
      const began=performance.now();
      issue=check(code);
      checkMs=performance.now()-began;
      if(issue)throw new Error('preflight');
      builder.validate();
      if(read(page)!==expected||!fs.lstatSync(page).isFile())throw new Error('source-changed');
    };
    let dispatched=false;
    let prepared=false;
    const desktop={
      inspect:()=>inspect(preflight),
      sign:signer.sign,
      prepareSource(){
        if(read(page)!==expected)throw new Error('source-changed');
        replace(code);
        prepared=true;
      },
      dispatch(){dispatched=true;},
      compile(baseId){
        if(state.baseBuildId!==baseId)throw new Error('stale-base');
        if(!eligible)return null;
        try{return builder.build(code);}
        catch(err){
          if(!['graph-changed','hermes-or-size','unexpected-binding','invalid-require-span'].includes(err.message))throw err;
          eligible=false;
          return null;
        }
      },
      verify(before){
        const after=inspect();
        if(after.pid!==before.pid||after.slot.seq!==before.slot.seq)throw new Error('stale-device');
        builder.validate();
        if(read(page)!==code)throw new Error('source-changed');
        return after.mark;
      },
    };
    const replace=text=>{
      const tmp=page+'.writing-'+process.pid;
      fs.writeFileSync(tmp,text,{flag:'wx',mode:0o600});
      fs.renameSync(tmp,page);
    };
    try{
      const receipt=await pushOnce({serial,timeoutMs:30000},{device,work,key,desktop});
      if(!activeCommit(receipt)){
        eligible=false;
        throw new Error('hot-cut-not-confirmed');
      }
      currentId=receipt.buildId;
      expected=code;
      return {ok:true,checkMs,elapsedMs:performance.now()-t,receipt};
    }catch(err){
      // Never revert a candidate behind a delayed device commit. Resume only
      // after the operator has reconciled an ambiguous delivery with the active slot.
      if(dispatched)uncertain=true;
      else if(prepared && read(page)===code)replace(expected);
      if(issue && err.message==='preflight')return {ok:false,reason:'preflight',issue};
      throw err;
    }
  }
  return {run,close,review:(source,id)=>reviewDesktop(check,source,id),startupMs:performance.now()-start};
}

async function main(){
  const [, ,work,key]=process.argv;
  if (!work||!key) throw new Error('work directory and signing key path required');
  const serial='emulator-5588';
  const device=new Device(serial);
  const session=await setup({work:path.resolve(work),key:path.resolve(key),device,serial,avd:'LiveOS_RN_Onboard'});
  emit({ready:true,startupMs:session.startupMs});
  try{
    for await(const line of readline.createInterface({input:process.stdin,crlfDelay:Infinity})){
      try{
        const request=JSON.parse(line);
        if(request.close)break;
        if(Object.hasOwn(request,'reviewSource')){
          emit(session.review(request.reviewSource,request.id));
        }else{
          emit(await session.run(request.source));
        }
      }
      catch(err){emit({ok:false,reason:/^[a-z-]+$/.test(err.message)?err.message:'publish-error'});}
    }
  }finally{await session.close();process.stdin.destroy();}
}
if(process.argv[1] && path.resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  main().catch(err=>{console.error('desktop initialization failed:',err.message.split('\n')[0].slice(0,154));process.exitCode=1;});
}
