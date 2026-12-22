"""Own the lifetime of one independent set of on-screen tools.

Model streams can overlap. Each slot has a distinct prompt, HTTP session,
module and React state. Only the compiler pipe and the device commit queue
are single-writer resources. A native selection is never inferred from layout.
"""
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass,field
from pathlib import Path
from threading import Event,Lock,RLock,Thread
from time import monotonic,monotonic_ns as ns,sleep
import json
import re

import float_runtime as f
from skydive_float import decisions,wait_file
from stream_prefix import project

MODES=('on_demand','parallel')
MARK=b'\n;globalThis.__liveFloatRegister('
END=b'});\n'


def mount(bundle,i,pending,*,turn=None,values=None):
    f.guard(bundle.count(MARK)==1 and bundle.endswith(END),'INVALID_MODULE')
    body=bundle.split(MARK)[1][:-len(END)]
    return (b'\n;globalThis.__liveFloatMount('+str(i).encode()+b','+body+
            (b'},true' if pending else b'},false')+
            (b'' if turn is None else b','+str(int(turn)).encode())+
            (b'' if not values else b','+json.dumps(values,ensure_ascii=True).encode())+b');\n')


def clean(raw):
    text=raw.lstrip()
    text=re.sub(r'^'+chr(96)*3+r'(?:jsx|mdx)?\r?\n','',text)
    if text.startswith('function usePage('):text='export '+text
    return text


class Stream:
    """Publish only complete root sections of an append-only MDX document.

    Section boundaries are only *candidates*. The normal MDX parser and native
    type checker accept or reject each, including incomplete map expressions.
    """
    def __init__(self,submit,*,implicit=False):
        self.implicit=implicit
        self.suffix={}
        self.last_doc=''
        self.count=0
        self.last_ns=0
        self.submit=submit
        self.text=''
        self.attempt=0
        self.cursor=0
        self.published_source=''
        self.lock=Lock()

    def feed(self,attempt,chunk):
        if attempt!=self.attempt:
            self.text=''
            self.cursor=0
            self.attempt=attempt
            self.count=0
            self.last_ns=0
        self.text+=chunk
        if len(self.text)>25000:return
        if self.implicit:
            now=ns()
            # The model can send several entire sections within 100 ms.
            # Budget by semantic change, not by time or simulated typing.
            if self.count>=5:return
            src=clean(self.text)
            if '<View' not in src or not ('>' in chunk or '}' in chunk or now-self.last_ns>=60_000_000):return
            part=project(src)
            if not part or self.incompatible(part.source):return
            key=re.sub(r'>\s+<','><',part.document)
            if key==self.last_doc:return
            if '</Text>' not in key and '{ui.' not in key and '</View>' not in part.source and '/>' not in part.source:return
            # Skip fragments in the middle of a short label or number until
            # there is a completed expression, text node or control.
            if part.closers.startswith('</Text>') and not part.source.endswith('}') and len(part.source.rsplit('>',1)[-1])<8:return
            if self.last_doc and self.last_ns and now-self.last_ns<15_000_000 and part.closers:return
            self.count+=1
            self.last_ns=now
            self.last_doc=key
            self.suffix[part.source]=part.closers
            self.submit(part.source,now)
            return
        if '>' not in chunk:return
        # A closing tag can straddle any two SSE packets. Do not pass an
        # unclosed root, an incomplete expression or a code fence to Hermes.
        src=clean(self.text)
        while True:
            pos=src.find('</View>',self.cursor)
            if pos<0:break
            self.cursor=pos+7
            prefix=src[:self.cursor]
            if not prefix.startswith('export function usePage('):continue
            # Only visit balanced roots; the compiler has the final say.
            if prefix.count('<View')!=prefix.count('</View>') and '/>' not in prefix:continue
            if self.incompatible(prefix):continue
            self.submit(prefix,ns())

    def incompatible(self,doc):
        with self.lock:
            if self.published_source and not doc.startswith(self.published_source):
                return 'Only append after the accepted prefix. Keep all prior code and usePage byte for byte.'
            return ''

    def accept(self,doc):
        with self.lock:
            if not doc.startswith(self.published_source) or self.published_source==doc:return False
            self.published_source=doc
            return True


@dataclass
class Slot:
    selected:bool=False
    future:object=None
    final:object=None
    error:str=''
    done:Event=field(default_factory=Event)
    stream:object=None
    latest:object=None
    sent:bool=False


class ToolGroup:
    @classmethod
    def from_voice(cls,voice,context,build,key,folder,report,current,*,lane=None,one=False):
        f.guard(voice.audible and voice.ended and voice.done,'INCOMPLETE_RTC')
        voice.require_live()
        text=voice.take(timeout=0)
        if one:
            from skydive_float import decision
            requests=[decision(text)]
        else:requests=decisions(text)
        return cls(requests,context,build,key,folder,report,current,voice.require_live,lane=lane)

    def __init__(self,requests,context,build,key,folder,report,current,live=lambda:None,*,lane=None,provider=None,one_shot=False):
        f.guard(1<=len(requests)<=4 and current(),'STALE_SCREEN')
        self.provider = f.ui_agent.provider if provider is None else provider
        self.one_shot = one_shot
        if provider is None:
            f.guard(self.provider.MODEL=='gpt-oss-120b','WRONG_PROVIDER')
        self.context,self.build,self.key,self.folder,self.report=context,build,key,Path(folder),report
        self.lane=lane
        self.current,self.live=current,live
        self.requests=requests
        self.buttons=[t for _,t in requests]
        self.labels=[b['label'] for b in self.buttons]
        self.state=[Slot() for _ in requests]
        self.stages=[dict(calls=[],renders=[]) for _ in requests]
        self._lock=RLock()
        self._pipe=Lock()
        self._stop=Event()
        self._selection=Event()
        self._history=[]
        self._last=0
        self._seen=0
        self.error=''
        self.revision=0
        self._watch=None
        self._channels=[]
        self._workers=ThreadPoolExecutor(len(requests),thread_name_prefix='widget')
        self._commits=ThreadPoolExecutor(1,thread_name_prefix='mount')
        report.update(widgets=self.stages,triggers=self.buttons,visits=[],order=[],
                      model=self.provider.MODEL,decided_ns=ns())
        try:
            f.write('mic','off')
            f.write('trigger',json.dumps(dict(widgets=self.buttons),ensure_ascii=False))
            bounds=wait_file('buttons.json')
            f.guard([b['label'] for b in bounds]==self.labels,'WRONG_ANCHORS')
            self.mode=f.read('generation-mode',raw=True)
            f.guard(self.mode in MODES,'BAD_GENERATION_MODE')
            report.update(mode=self.mode,buttons=bounds)
            # Only the RN shell is preloaded; no component or mock UI here.
            shell=build.header+b'\n;globalThis.__liveFloatStart('+json.dumps(self.labels).encode('ascii')+b',-1,null);\n'
            self._commits.submit(self._warm,shell)
            self._channels=[self.provider.SpeechConnection() for _ in requests]
            if self.mode=='parallel':
                with self._lock:
                    for i in range(len(requests)):self._start(i)
            if lane:
                lane.selection=self._select
                # A tap racing the end of the entrance animation is still real.
                for e in list(lane.events):
                    if e['type']=='selection':self._select(e)
                self._watch=Thread(target=self._watch_lane,daemon=True)
            else:
                self._watch=Thread(target=self._observe,name='native-selections',daemon=True)
            self._watch.start()
        except BaseException:
            self.close()
            raise

    def prime_connection(self,index):
        """TLS only. An actual selection is still required to send the first token."""
        with self._lock:
            if self.mode!='on_demand' or self.state[index].future is not None:return False
            channel=self._channels[index]
        return channel.prepare()

    def _warm(self,shell):
        try:
            self._check()
            f.guard(self.current(),'STALE_SCREEN')
            self.report['host_sha']=f.publish(shell)
            self.report['host_ns']=ns()
        except Exception as e:self._abort(e)

    def _abort(self,e):
        self.error=str(e)[:120]
        self._stop.set()
        self._selection.set()
        for state in self.state:state.done.set()

    def _watch_lane(self):
        while not self._stop.wait(.1):
            if self.lane.done.is_set():
                self._abort(RuntimeError(self.lane.failure or 'SESSION_ENDED'))
                return

    def _observe(self):
        try:
            while not self._stop.is_set():
                rows=f.read('selections.json')
                if f.read('closed',raw=True):
                    self._abort(RuntimeError('SESSION_ENDED'))
                    return
                if rows:
                    for row in rows:
                        if row['ns']>self._last:self._select(row)
                self._stop.wait(.035)
        except Exception as e:self._abort(e)

    def _select(self,event):
        with self._lock:
            if self._stop.is_set() or event['ns']<=self._last:return
            self._last=event['ns']
            i=event['index']
            if i==-1:return
            f.guard(type(i) is int and 0<=i<len(self.state),'WRONG_SELECTION')
            slot=self.state[i]
            visit=dict(index=i,receipt=event,observed_ns=ns(),reused=slot.selected)
            self.report['visits'].append(visit)
            if not self._history:
                self.report.update(button=self.report['buttons'][i],open=event)
            self._history.append(i)
            if not slot.selected:
                slot.selected=True
                if slot.future is None:self._start(i)
                elif slot.final is not None or slot.error:
                    self._commits.submit(self._finish,i)
                elif slot.latest:
                    self._commits.submit(self._preview,i,*slot.latest)
            self._selection.set()

    def _start(self,i):
        slot=self.state[i]
        if slot.future is not None:return
        slot.stream=Stream(lambda source,at:self._prefix(i,source,at),implicit=True)
        slot.stream.single=len(self.requests)==1
        self.report['order'].append(i)
        slot.future=self._workers.submit(self._generate,i)

    def _check(self):
        f.guard(not self._stop.is_set(),self.error or 'SESSION_ENDED')
        self.live()

    def _compile(self,doc):
        with self._pipe:
            self._check()
            return self.build(doc)

    def _generate(self,i):
        stage=self.stages[i]
        state=self.state[i]
        try:
            self._check()
            out=self.folder/('tool-%d'%i)
            out.mkdir(mode=0o700)
            stage['activated_ns']=ns()
            final=f.generate(self.requests[i][0],self.context,self._compile,self.key,self._channels[i],
                             out,stage,current=self.lane.valid if self.lane else self.current,live=self._check,stream=state.stream,
                             provider=self.provider,one_shot=self.one_shot)
            source=(out/('widget-%d.mdx'%len(stage['calls']))).read_text()
            with self._lock:
                state.final=(final,source)
        except Exception as e:
            with self._lock:
                state.error=stage['failure']=str(e)[:160]
        finally:
            self._channels[i].close()
            with self._lock:
                stage['connection_closed_ns']=ns()
                if all('connection_closed_ns' in s for s in self.stages):
                    self.report['model_closed_ns']=ns()
                if state.selected and not state.sent and not self._stop.is_set():
                    self._commits.submit(self._finish,i)

    def _prefix(self,i,doc,at):
        with self._lock:
            state=self.state[i]
            state.latest=(doc,at)
            if state.selected and not self._stop.is_set():
                self._commits.submit(self._preview,i,doc,at)

    def _preview(self,i,doc,at):
        slot=self.state[i]
        if slot.sent or self._stop.is_set():return
        if slot.stream.incompatible(doc):return
        if self.lane and slot.stream.published_source and slot.latest[0]!=doc:
            return  # Collapse queued prefixes when the device is already a frame behind.
        try:
            raw,_,issue=self._compile(dict(stream='partial',source=doc+slot.stream.suffix.get(doc,'')))
            if issue:
                self.stages[i].setdefault('skipped',[]).append(issue[:100])
                return
            if slot.final and not slot.final[1].startswith(doc):return
            if not slot.stream.accept(doc):return
            self._push(i,mount(raw,i,True),'partial',at,doc)
        except Exception as e:self._abort(e)

    def _finish(self,i):
        slot=self.state[i]
        if slot.sent or self._stop.is_set():return
        slot.sent=True
        try:
            if slot.final and not slot.error:
                raw,doc=slot.final
                slot.error=slot.stream.incompatible(doc)
            if slot.error:
                self._push(i,('\n;globalThis.__liveFloatFail(%d);\n'%i).encode(),'failed',ns(),'')
            else:
                self._push(i,mount(raw,i,False),'complete',ns(),doc)
        except Exception as e:self._abort(e)
        finally:slot.done.set()

    def _push(self,i,code,phase,at,doc):
        self._check()
        f.guard(self.lane.valid() if self.lane else self.current(),'STALE_SCREEN')
        stage=self.stages[i]
        t=dict(phase=phase,source_ns=at,bytes=len(doc.encode()),start_ns=ns(),source_sha=f.digest(doc.encode()))
        t['implicit']=self.state[i].stream.suffix.get(doc,'')
        stage.setdefault('publish_start_ns',t['start_ns'])
        self.revision+=1
        if self.lane:
            sha,tree,frame=self.lane.push(code,self.revision)
        else:
            sha=f.publish(code,split=True)
            end=monotonic()+5
            while True:
                self._check()
                tree=f.read('tree.json')
                if tree and tree.get('revision')==self.revision:break
                f.guard(monotonic()<end,'STALE_STREAM_COMMIT')
                sleep(.015)
            frame=f.read('frame.json')
        status=tree['slots'][i]
        f.guard(status['complete']==(phase=='complete') and status.get('failed',False)==(phase=='failed'),'WRONG_COMMIT')
        t.update(sha=sha,revision=self.revision,displayed=tree['slot']==i,
                 samples=status['samples'],frame=frame,ack_ns=ns())
        if t['displayed']:
            t['items']=tree['items']
        stage['renders'].append(t)
        stage.update(frame=frame,ack_ns=t['ack_ns'],active_sha=sha)
        if self.report.get('open',{}).get('index')==i:
            self.report.update(frame=frame,publish_start_ns=stage['publish_start_ns'])
        self.report.update(ack_ns=t['ack_ns'],bundle_sha=sha)

    def activate(self,timeout=60):
        """QA wait only. The observer keeps all other clicks live during this wait."""
        end=monotonic()+timeout
        while True:
            self._check()
            with self._lock:
                if self._seen<len(self._history):
                    i=self._history[self._seen]
                    self._seen+=1
                    break
                self._selection.clear()
            if not self._selection.wait(max(0,end-monotonic())):return None
        f.guard(self.state[i].done.wait(65),'RENDER_TIMEOUT')
        self._check()
        f.guard(not self.state[i].error,self.state[i].error or 'GENERATION_FAILED')
        return i

    def close(self):
        if self.lane:self.lane.selection=None
        self._stop.set()
        self._selection.set()
        for state in self.state:state.done.set()
        if self._watch:self._watch.join(timeout=4)
        for c in self._channels:c.close()
        self._workers.shutdown(wait=True,cancel_futures=True)
        self._commits.shutdown(wait=True,cancel_futures=True)
        self.key=None

