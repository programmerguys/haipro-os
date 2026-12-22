import json
import sys
import time
import unittest
from pathlib import Path
from unittest.mock import patch,Mock
from tempfile import TemporaryDirectory
from types import SimpleNamespace

HERE=Path(__file__).resolve().parent
with patch.object(sys,'path',[str(HERE),str(HERE.parent/'live-voice-edit'),str(HERE.parent/'live-onboard-avd'),*sys.path]):
    import generative_turns as turns
    import tool_stream

class Host:
    def __init__(self):
        self.events=[]
        self.signals=[]
        self.failures=[]
    def model_started(self,slot,turn):
        self.signals.append((slot,turn))
        return True
    def wait(self,f,start,timeout):
        for event in self.events[start:]:
            if f(event):return event
        raise TimeoutError()
    def valid(self):return True
    def push(self,blob,version):
        if b'__liveFloatFail(' in blob:
            self.failures.append(version)
            return 'failed',{},{}
        assert b',false,'+str(version).encode()+b');' in blob
        return 'stamp',{'turn':version,'complete':True},{}
    def touch(self):
        action=dict(action_id='1:1',turn=1,label='Pick',serial=1,intent='select item',patch={'key':3},revision=1,slot=0)
        screen={'type':'tree','slot':0,'revision':1,'ns':1,'frame':dict(x=10,y=20,density=1,w=200,h=200),'tree':dict(items=[dict(type='button',disabled=False,label='Pick',x=10,y=10,w=100,h=50)])}
        self.events.extend([screen,dict(type='touch',revision=1,slot=0,down={'ns':2},up={'ns':3,'x':40,'y':40}),{**screen,'tree':{'event':action}}])
        self.events.append(self.events[-1])

class TurnTest(unittest.TestCase):
    def test_fresh_input_only_and_context(self):
        lane=Host()
        seen=[]
        def send(key,body,on_delta,**kw):
            data=json.loads(body['messages'][1]['content'])
            seen.append(data)
            on_delta('page')
            stamp=time.monotonic_ns()
            return 'page',dict(reported_model='test',request_ns=stamp,completion_ns=stamp)
        provider=SimpleNamespace(SpeechConnection=Mock,MODEL='test',complete=send)
        def build(doc):return tool_stream.MARK+b'function(React,require,exports){'+tool_stream.END,'',''
        with TemporaryDirectory() as tmp:
            session=turns.TurnSession(lane,build,provider,None,'goal',{},dict(label='open'),tmp,{},facts=lambda s:{'size':len(s)})
            self.addCleanup(session.close)
            with self.assertRaises(TimeoutError):session.advance(0)
            self.assertFalse(seen)
            lane.events.append(dict(type='selection',index=0,ns=1))
            session.advance(0)
            self.assertEqual(len(seen),1)
            self.assertNotIn('previous_mdx',seen[0])
            with self.assertRaises(TimeoutError):session.advance(0)
            lane.touch()
            session.advance(0)
            self.assertEqual(seen[1]['state'],dict(key=3))
            self.assertEqual([r['facts']['size'] for r in seen],[0,1])
            self.assertEqual(seen[1]['previous_mdx'],'page')
            self.assertEqual(seen[1]['action']['label'],'Pick')
            with self.assertRaises(TimeoutError):session.advance(0)
            self.assertEqual(len(seen),2)
            self.assertEqual(lane.signals,[(0,1),(0,2)])

    def test_state_is_inert_and_bounded(self):
        self.assertEqual(turns.patch_state({'k':False},{'k':None,'c':1}),{'c':1})
        for bad in [[],{'y':{}},{'x':[1]},{'k':float('nan')},{'__proto__':'a'}]:
            with self.assertRaises(RuntimeError):turns.patch_state({},bad)

    def test_loopback_flash_options_and_verified_model(self):
        from deepseek_flash import Flash
        provider=Flash(tunnel_port=13445)
        lane=Host()
        request=[]
        def send(key,body,on_delta,**kw):
            request.append(body)
            on_delta('page')
            stamp=time.monotonic_ns()
            return 'page',dict(reported_model='deepseek-flash' if len(request)==1 else 'other-flash',
                               request_ns=stamp,completion_ns=stamp)
        def build(doc):
            return tool_stream.MARK+b'function(React,require,exports){'+tool_stream.END,'',''
        with TemporaryDirectory() as tmp,patch.object(provider,'complete',side_effect=send):
            session=turns.TurnSession(lane,build,provider,None,'goal',{},dict(label='open'),tmp,{})
            self.addCleanup(session.close)
            with self.assertRaises(TimeoutError):session.advance(0)
            self.assertEqual(request,[])
            lane.events.append(dict(type='selection',index=0,ns=1))
            session.advance(0)
            self.assertNotIn(session.update_guide,request[0]['messages'][0]['content'])
            self.assertEqual(request[0]['model'],'deepseek/deepseek-flash')
            self.assertEqual(request[0]['thinking'],{'type':'disabled'})
            self.assertNotIn('reasoning_format',request[0])
            self.assertNotIn('max_completion_tokens',request[0])
            lane.touch()
            with self.assertRaisesRegex(RuntimeError,'MODEL_MISMATCH'):session.advance(0)
            self.assertTrue(request[1]['messages'][0]['content'].endswith(session.update_guide))
            self.assertEqual(lane.failures,[2])

    def test_edit_rebuilds_document_or_repairs_one_bad_anchor(self):
        for anchor in ('old', 'missing'):
            with self.subTest(anchor=anchor), TemporaryDirectory() as tmp:
                lane=Host()
                responses=iter(['old', json.dumps({'edits':[{'find':anchor,'replace':'new'}]}), 'repaired'])
                built=[]
                def send(key,body,on_delta,**kw):
                    raw=next(responses)
                    if on_delta:
                        on_delta('')
                        on_delta(raw[:1])
                        on_delta(raw[1:])
                    stamp=time.monotonic_ns()
                    return raw,dict(reported_model='test',request_ns=stamp,completion_ns=stamp)
                def build(doc):
                    built.append(doc['source'])
                    return tool_stream.MARK+b'function(React,require,exports){'+tool_stream.END,'',''
                provider=SimpleNamespace(SpeechConnection=Mock,MODEL='test',complete=send)
                session=turns.TurnSession(lane,build,provider,None,'goal',{},dict(label='open'),tmp,{})
                self.addCleanup(session.close)
                lane.events.append(dict(type='selection',index=0,ns=1))
                session.advance(0)
                lane.touch()
                turn=session.advance(0)
                self.assertEqual(len(turn['calls']),1 if anchor=='old' else 2)
                self.assertEqual(built,['old','new' if anchor=='old' else 'repaired'])
                self.assertEqual(lane.signals,[(0,1),(0,2)])
                self.assertEqual(len(turn['renders']),1)
                self.assertEqual(session.source,built[-1])
