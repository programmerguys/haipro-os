#!/usr/bin/env python3
"""Synthetic, constrained cache test only. Generated source is never executed."""
import json,subprocess
from compare import OUT,MODELS,RUNNER,write,sha
report={'scope':'synthetic prefix reuse only, fixed output X, not a quality benchmark','models':[]}
for index,model in enumerate(MODELS):
    header='<|im_start|>system\n'+'read only '*96+'<|im_end|>\n'
    question='<|im_start|>user\nOutput X.<|im_end|>\n'
    start='<|im_start|>assistant\n'+('<think>\n\n</think>\n\n' if index else '')
    first=header+question+start
    second=first+'X<|im_end|>\n'+question+start
    diverged=first+'Y<|im_end|>\n'+question+start
    wire=''.join(json.dumps(dict(prompt=q,grammar='root ::= "X"\n',temperature=0,max_tokens=3),ensure_ascii=False)+'\n' for q in [first,second,second,diverged]).encode()
    process=subprocess.run([str(RUNNER),'-m',str(model),'--ctx-size','8192','--threads','5','--jsonl'],input=wire,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=40,check=True)
    results=[json.loads(row) for row in process.stdout.splitlines()]
    assert len(results)==4 and all(r['text']=='X' and r['finish_reason']=='eog' for r in results)
    report['models'].append(dict(model=model.name,requestsSha256=sha(wire),results=dict(zip(['initial','append','repeat','fork'],results))))
    print(model.name,[(r['prompt_tokens'],r['cached_tokens'],r['prefill_ms']) for r in results],flush=True)
    write(OUT/'cache.json',report)
