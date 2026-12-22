"""One independently generated MDX document per committed Android action.

There is no route table. Only a selection or a new, observed Next press can
start a model call. The screen renderer and the driver are independent.
"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from time import monotonic_ns as ns, monotonic
import json
import math
import re

from cerebras_patch import patch as patch_source
import float_runtime as f
import tool_stream as stream

GUIDE = Path(__file__).parent / 'float-js' / 'turn.md'


def patch_state(current, patch):
    f.guard(type(patch) is dict and len(patch) <= 40, 'BAD_PATCH')
    state = dict(current)
    for key, v in patch.items():
        f.guard(isinstance(key, str) and 0 < len(key) <= 80 and key not in (
            'constructor', '__proto__', 'prototype'), 'BAD_FIELD')
        if v is None:
            state.pop(key, None)
            continue
        f.guard((isinstance(v, str) and len(v) <= 256) or type(v) is bool or
                (type(v) in (int, float) and abs(v) < 2**53 and math.isfinite(v)), 'BAD_VALUE')
        state[key] = v
    f.guard(len(json.dumps(state)) < 8192, 'STATE_LIMIT')
    return state


def buttons(event):
    frame=event['frame']
    return [e for e in event['tree']['items'] if e['type']=='button' and not e['disabled']
            and e['label'] not in ('关闭浮层','收起浮层') and e['label'].strip()
            and all(0 < (e[p]+e[size]/2)*frame['density'] < frame[size]
                    for p,size in [('x','w'),('y','h')])]


def hit(e,p,b):
    return all(b[k] <= (p[k]-e['frame'][k])/e['frame']['density'] <= b[k]+b[size]
               for k,size in [('x','w'),('y','h')])


class ActionStream:
    """Consume the Android selection / touch pair once, independent of provider."""
    def __init__(self,lane,request,spec,report):
        self.lane=lane
        self.spec=spec
        self.request=request
        self.events=lane.events
        self.cursor=0
        self.report=report
        self.turns=report['turns']=[]
        self.history=[]
        self.revision=0
        self.serial=0
        self.closed=False

    def _event(self,timeout):
        target=len(self.history)
        def match(e):
            if e['type']=='selection':return True
            if e['type']!='tree' or not target:return False
            a=e['tree'].get('event') or {}
            return a.get('slot')==0 and a.get('turn')==target and a.get('serial',0)>self.serial
        e=self.lane.wait(match,self.cursor,timeout=timeout)
        idx=self.events.index(e,self.cursor)
        self.cursor=idx+1
        if not target:
            f.guard(e['type']=='selection' and e['index']==0,'NOT_SELECTED')
            return dict(label=self.spec['label'],tap_ns=e['ns'],serial=0,action_id='open',intent=self.request,patch={}),{}
        f.guard(e['type']=='tree' and e['slot']==0,'PANEL_CLOSED')
        a=e['tree']['event']
        f.guard(a['action_id']==str(target)+':'+str(a['serial']) and a['serial']>self.serial
                and self.turns[-1]['first_revision']<=a['revision']<=self.revision,'STALE_ACTION')
        touch=next((t for t in reversed(self.events[:idx]) if t['type']=='touch' and t.get('up')
                    and t.get('slot')==0 and t['revision']==a['revision']),None)
        f.guard(touch is not None,'NO_TOUCH')
        before=next((t for t in reversed(self.events[:idx]) if t['type']=='tree' and t.get('slot')==0
                     and t['revision']==a['revision'] and t['ns']<=touch['down']['ns']),None)
        f.guard(before and any(i['label']==a['label'] and hit(before,touch['up'],i)
                               for i in buttons(before)),'NO_ACTION_TARGET')
        f.guard(isinstance(a['intent'],str) and 0<len(a['intent'])<=512,'BAD_INTENT')
        self.serial=a['serial']
        return dict(a,tap_ns=touch['up']['ns']),before['tree']

    def _check(self):
        f.guard(not self.closed and self.lane.valid(),'SESSION_CLOSED')
        f.guard(not any(e['type']=='selection' for e in self.events[self.cursor:]),'SELECTION_CHANGED')

class TurnSession(ActionStream):
    def __init__(self, lane, compiler, provider, key, request, visible, spec, folder, report, *, facts=None, contract="", bind=None, guide=None):
        super().__init__(lane,request,spec,report)
        self.compiler=compiler
        self.provider=provider
        self.channel=provider.SpeechConnection()
        self.key=key
        self.visible=visible
        self.out=Path(folder)
        self.guide=(guide if guide is not None else GUIDE.read_text())+contract
        self.update_guide=GUIDE.with_name('turn-update.md').read_text()
        self.facts=facts
        self.bind=bind
        (self.out/'guide.md').write_text(self.guide)
        (self.out/'update.md').write_text(self.update_guide)
        self.report.update(model=provider.MODEL,request=request,trigger=spec,
                           guide_sha=f.digest(self.guide.encode()))
        self.state={}
        self.source=''
        self.executor=ThreadPoolExecutor(1,thread_name_prefix='mdx-commit')

    def start(self):
        f.write('trigger',json.dumps({'widgets':[self.spec]},ensure_ascii=False))
        rect=stream.wait_file('buttons.json')[0]
        label=json.dumps([self.spec['label']]).encode()
        header=self.compiler.header+b'\n;globalThis.__liveFloatStart('+label+b',-1,null,false,true);\n'
        f.publish(header)
        self.lane.wait(lambda e:e['type']=='tree' and e['tree']['revision']==0,timeout=9)
        self.channel.prepare()  # network handshake only
        return rect

    def close(self):
        self.closed=True
        self.channel.close()
        self.executor.shutdown(wait=True,cancel_futures=True)
        self.key=None

    def advance(self,timeout=70):
        action,previous=self._event(timeout)
        self._check()
        try:
            return self._generate(action,previous)
        except Exception:
            # Drain any concurrent previews before releasing the active control.
            # Do not touch an unrelated slot or obscure the original error.
            try:
                self.executor.submit(lambda:None).result()
                self._check()
                self.lane.push(b'\n;globalThis.__liveFloatFail(0);\n',self.revision+1)
                self.revision+=1
            except Exception:
                self.report['feedback_delivery_failed']=True
            raise

    def _generate(self,action,previous):
        next_state=patch_state(self.state,action['patch'])
        number=len(self.history)+1
        body=dict(request=self.request,visible=self.visible,state=next_state,
                  action={k:action[k] for k in ('label','intent','patch')})
        values={}
        if self.facts is not None:
            current_facts=self.facts(next_state)
            if self.bind:
                body["facts"],values=self.bind(current_facts)
            else:
                body["facts"]=current_facts
        if self.history:
            body.update(history=self.history[-10:],previous_mdx=self.source,
                        current_text=[it['label'] for it in previous['items'] if it['type']=='text'])
        if values:
            body.pop('current_text',None)  # Never resubmit previous amounts as instructions.
        folder=self.out/('turn-%02d'%number)
        folder.mkdir(mode=0o700)
        turn=dict(id=number,**action,renders=[],calls=[],received_ns=ns(),base_revision=self.revision)
        if values:turn["bindings"]=values
        self.turns.append(turn)
        encoded=json.dumps(body,ensure_ascii=False,separators=(',',':'))
        (folder/'input.json').write_text(encoded)
        turn['input_sha']=f.digest(encoded.encode())
        guide=self.guide
        edit=bool(self.history and action['patch'])
        if edit:
            guide+='\n'+self.update_guide
        turn['guide_sha']=f.digest(guide.encode())
        messages=[dict(role='system',content=guide),dict(role='user',content=encoded)]
        queue=[]
        def push(mod,source,partial):
            self._check()
            code=stream.mount(mod,0,partial,turn=number,values=values)
            start=ns()
            version=self.revision+1
            sha,tree,frame=self.lane.push(code,version)
            self.revision=version
            f.guard(tree.get('turn')==number and tree['complete']!=partial,'TURN_MISMATCH')
            turn.setdefault('first_revision',version)
            turn['renders'].append(dict(revision=version,sha=sha,frame=frame,partial=partial,
                                        start_ns=start,ack_ns=ns(),source_sha=f.digest(source.encode())))
            if not partial:turn['final_revision']=version
        def binding_issue(doc):
            if not values:return ''
            refs=set(re.findall('【[^【】]+】',doc))
            if refs-set(values) or re.search(r'[0-9][0-9.]*\s*元|[¥￥]\s*\d',doc):
                return '金额必须逐字使用本轮 facts 中的【字段】。标签自带元，不能自写金额或旧字段。'
            return ''
        def preview(source):
            if candidate.incompatible(source) or len(turn['renders'])>=3:return
            text=source+candidate.suffix.get(source,'')
            if binding_issue(text) or '【' in re.sub('【[^【】]+】','',text):return
            mod,_,err=self.compiler(dict(stream='partial',source=text,state=next_state))
            if err:
                turn.setdefault('preview_skips',[]).append(err[:130])
                return
            if candidate.accept(source):push(mod,source,True)
        def submit(source,at):
            # Do not show an empty root, skeleton, or a half-built control.
            if not re.search(r'</Text>|<Next\s[^>]*?/>',source):return
            # An existing surface stays interactive-looking but locked until
            # a complete new control can take over, never a text-only flash.
            if number>1 and not re.search(r'</Next\s*>|<Next\s[^>]*?/>',source):return
            if not queue or queue[-1].done():queue.append(self.executor.submit(preview,source))
        candidate=stream.Stream(submit,implicit=True)
        def delta(text):
            self._check()
            if not text:return
            if 'first_delta_ns' not in turn:
                turn['first_delta_ns']=ns()
                if self.lane.model_started(0,number):
                    turn['signal_sent_ns']=ns()
            if not edit:candidate.feed(1,text)
        for attempt in range(2):
            self._check()
            options=(self.provider.chat_options(5400) if hasattr(self.provider,'chat_options') else
                     dict(temperature=.22,reasoning_format='hidden',reasoning_effort='medium',max_completion_tokens=5400))
            raw,metrics=self.provider.complete(self.key,dict(
                model=self.provider.MODEL,stream=True,messages=messages,**options),
                deadline=monotonic()+32,channel=self.channel,on_delta=delta if not attempt else None)
            f.guard(metrics.get('reported_model') in (self.provider.MODEL,self.provider.MODEL.rsplit('/',1)[-1]),
                    'MODEL_MISMATCH')
            metrics['raw_sha']=f.digest(raw.encode())
            turn['calls'].append(metrics)
            turn.setdefault('request_ns',metrics['request_ns'])
            turn['completion_ns']=metrics['completion_ns']
            is_patch=edit and not attempt and raw.lstrip().startswith(('{',chr(96)*3+'json'))
            ext='json' if is_patch else 'mdx'
            (folder/f'raw-{attempt+1}.{ext}').write_text(raw)
            metrics['format']=ext
            for job in queue:job.result()
            try:
                if is_patch:
                    doc,edits=patch_source(self.source,raw)
                    metrics['edits']=len(edits)
                else:
                    doc=stream.clean(f.single_pass.decode(raw))
                f.guard(f.ui_agent.source_ok(doc),'INVALID_SOURCE')
            except ValueError as exc:
                doc,err=None,str(exc)
            else:
                mod,tsx,err=self.compiler(dict(stream='final',source=doc,state=next_state))
                err=' '.join(why for why in (err,candidate.incompatible(doc),binding_issue(doc)) if why)
            metrics.update(check_ns=ns(),issue=err)
            if not err:
                (folder/'screen.mdx').write_text(doc)
                turn['source_sha']=f.digest(doc.encode())
                push(mod,doc,False)
                self.source=doc
                self.state=next_state
                self.history.append(body['action'])
                return turn
            if edit and not attempt:
                # No partial edit is ever mounted. On a bad anchor or invalid
                # edited document recover using an ordinary bounded full turn.
                messages=[dict(role='system',content=self.guide),dict(role='user',content=encoded),
                    dict(role='assistant',content=doc or raw),dict(role='user',content=
                    '此次修改未通过校验。根据当前操作和最新数据，修复并输出完整 MDX，不要 JSON。'+err[:380])]
                continue
            correction='只修复重复操作，保留最新账本。' if 'UNCHANGED_PATCH' in err else '仅修复当前一屏的预检错误，保留所有动作与数据。'
            if attempt:break
            messages.extend([dict(role='assistant',content=doc),dict(role='user',content=
                correction+'已经显示的前缀必须逐字保留。返回完整 MDX。'+
                f.repair_guide(doc,err,bool(candidate.published_source))+err[:450])])
        raise RuntimeError('MDX_REJECTED: '+err[:175])
