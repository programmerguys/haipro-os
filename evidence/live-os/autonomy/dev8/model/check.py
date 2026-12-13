#!/usr/bin/env python3
"""Static checker only. No candidate is ever evaluated or written into application sources."""
from compare import OUT,MODELS,CHECK,write,sha
import hashlib,json,difflib,subprocess
from pathlib import Path

def u16(s):return len(s.encode('utf-16-le'))//2
def digest(p):
 with p.open('rb') as f:
  h=hashlib.sha256()
  for chunk in iter(lambda:f.read(8<<20),b''):h.update(chunk)
  return h.hexdigest()

def test(i,text):
 if i==0:
  key='src/components/AgentChatScreen.tsx'
  old=Path('system/agent-app',key).read_text()
  anchor='setAttachMenu(attachMenu === props.draftSessionId ? null : props.draftSessionId)'
  assert old.count(anchor)==1
  prefix,tail=old.split(anchor)
 else:
  key='src/SensorAudit.ts'
  prefix='function panel(readings:readonly (number|null)[],tray:{clear():void;save(value:number):void}) { return () => '
  tail='; }\n'
  old=prefix+'{ tray.save(0); }'+tail
 after=prefix+text+tail
 request=dict(path=key,before=old,after=after,callbackSpan=f'{u16(prefix)}:{u16(prefix)+u16(text)}')
 row=dict(before=sha(old.encode()),after=sha(after.encode()),checker=json.loads(subprocess.check_output([str(CHECK)],input=json.dumps(request).encode(),env={},timeout=15)))
 if not i:
  data=[dict(path=key,baseline=row['before'],effective=row['after'],againstFactory=list(difflib.unified_diff(old.splitlines(True),after.splitlines(True),n=0)))]
  audit="const {audit}=require('./flavors/haipro/liveos/acceptance/check-candidate-types.cjs');console.log(JSON.stringify(audit(JSON.parse(require('fs').readFileSync(0,'utf8')))))"
  row['project']=json.loads(subprocess.check_output(['node','-e',audit],input=json.dumps(data).encode(),timeout=55))
 return row

answers=json.loads((OUT/'generations.json').read_text())['models']
assert len(answers)==2
report={'scope':'Static parse and types, no generated code executed; only original callback receives full project check','checkerSha256':digest(CHECK),'models':[]}
for file,m in zip(MODELS,answers):
 assert file.name==m['model']
 results=m['results'][:2]
 entry={'model':m['model'],'sha256':digest(file),'cases':[test(i,x['text']) if x.get('finish_reason')=='eog' and x['text']!='SKIP' else {'declinedOrTruncated':True} for i,x in enumerate(results)]}
 report['models'].append(entry)
 print(file.name,[(e.get('checker',{}).get('ok'),len(e.get('checker',{}).get('errors',[])),e.get('project',{}).get('errorCount')) for e in entry['cases']],flush=True)
 write(OUT/'static.json',report)
