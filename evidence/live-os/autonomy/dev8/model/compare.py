#!/usr/bin/env python3
"""Offline host-only generation. Run from worktree root with python3 -B. No candidate evaluation."""
from pathlib import Path
import hashlib,json,subprocess,time
OUT=Path('out/dev8/evaluation')
RUNNER=Path('out/dev2/inference/host/liveos-infer')
CHECK=Path('out/dev7/check-host')
INPUT=Path('out/dev7/input.jsonl')
MODELS=[Path('out/dev2/models/Qwen3-4B-Instruct-2507-Q4_K_M.gguf'),Path('out/dev8/models/Qwen3.5-4B-Q4_K_M.gguf')]
BASE=json.loads(INPUT.read_text())
SYSTEM=BASE['prompt'].split('<|im_start|>user\n')[0]
TASK="""Current handler: tray.save(0)
Owner request: 在现有传感器面板点击时，只取最近五个有限数值，先去掉 null、NaN 和无穷大，再取最后五个。保留零和负数。若少于三个有效值，调用一次 tray.clear() 并立即返回。否则只调用一次 tray.save，传入这些值的中位数。偶数个值取中间两数的算术平均值。不能改变原始数组，不能改变其他状态。
Inputs already in scope: readings (readonly (number | null)[]), tray (clear():void, save(value:number):void).
Use plain JavaScript. No new hooks or invented properties. No code comments."""
SECOND={**BASE,'prompt':SYSTEM+'<|im_start|>user\n'+TASK+'<|im_end|>\n<|im_start|>assistant\n'}
def sha(s):return hashlib.sha256(s).hexdigest()
def write(p,d):p.write_text(json.dumps(d,indent=2,ensure_ascii=False)+'\n')
def main():
    rows=[]
    for i,path in enumerate(MODELS):
        prompts=[{**q,'prompt':q['prompt']+('<think>\n\n</think>\n\n' if i else '')} for q in [BASE,SECOND]]
        # A final one-token duplicate request isolates cache behavior. This is not a quality sample.
        prompts.append({**prompts[1],'max_tokens':1})
        wire=''.join(json.dumps(q,ensure_ascii=False,separators=(',',':'))+'\n' for q in prompts).encode()
        t=time.monotonic()
        proc=subprocess.run([str(RUNNER),'-m',str(path),'--ctx-size','8192','--threads','5','--jsonl'], input=wire,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=85)
        out=[json.loads(s) for s in proc.stdout.splitlines()]
        row={'model':path.name,'bytes':path.stat().st_size,'processExit':proc.returncode,'hostProcessMs':round((time.monotonic()-t)*1000),'requestSha256':sha(wire),'results':out}
        rows.append(row)
        write(OUT/'generations.json',{'scope':'offline host only; two quality prompts then one 1-token cache control; no execution','runnerSha256':sha(RUNNER.read_bytes()),'baseSha256':sha(INPUT.read_bytes()),'models':rows})
        print(path.name,proc.returncode,[(x.get('completion_tokens'),x.get('cached_tokens'),x.get('elapsed_ms'),x.get('finish_reason')) for x in out],flush=True)
if __name__=='__main__':main()
