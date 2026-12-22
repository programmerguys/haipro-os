// Build-time only. No generated JS is evaluated by the compiler.
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import readline from 'node:readline';
import {reviewNative} from './mdx/quality.mjs';
import {compileNative, surfaces} from './mdx/native.mjs';

export {compileNative, surfaces};

function run(target,source) {
  try {
    const code=compileNative(target,source);
    const findings=reviewNative(code,{surface:target,width:360,height:730});
    if (findings.length) return {ok:false,issue:'MDX_QUALITY '+findings.slice(0,3).join(' / ')};
    return {ok:true,code};
  }
  catch (e) {
    return {ok:false,issue:/^MDX_[A-Z_]+( L\d+:\d+)?$/.test(e.message)?e.message:'MDX_COMPILE'};
  }
}
if (process.argv[1] && path.resolve(process.argv[1])===fileURLToPath(import.meta.url)) {
  if (process.argv[2]==='--worker') {
    for await (const line of readline.createInterface({input:process.stdin,crlfDelay:Infinity})) {
      let result;
      try { const {target,source}=JSON.parse(line); result=run(target,source); }
      catch {result={ok:false,issue:'MDX_REQUEST'};}
      process.stdout.write(JSON.stringify(result)+'\n');
    }
  } else {
    const result=run(process.argv[2],fs.readFileSync(0,'utf8'));
    if (result.ok && process.argv[3]==='--check') {
      try {
        const {checkDocuments}=await import('./mdx/check.mjs');
        const issue=checkDocuments([[process.argv[2],result.code]]);
        if (issue) Object.assign(result,{ok:false,issue});
      } catch {Object.assign(result,{ok:false,issue:'MDX_TYPECHECK'});}
    }
    if (result.ok) process.stdout.write(result.code);
    else {console.error(result.issue);process.exitCode=1;}
  }
}
