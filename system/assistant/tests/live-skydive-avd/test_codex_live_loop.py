"""Exercise the local Codex protocol without making requests or opening an AVD."""
import json
import unittest
from codex_live_loop import LiveCodex

class Playback(LiveCodex):
    def __init__(self, incoming):
        self.thread='owner'
        self.report={'signals':[]}
        self.incoming=iter(incoming)
        self.sent=[]

    def send(self, **packet):
        self.sent.append(packet)

    def receive(self,deadline):
        return 1,next(self.incoming)

start={'id':4,'result':{'turn':{'id':'turn'}}}
end={'method':'turn/completed','params':{'threadId':'owner','turn':{'id':'turn','status':'completed'}}}
def publish(i,final=False,thread='owner'):
    return dict(id=100+i,method='item/tool/call',params=dict(threadId=thread,turnId='turn',
        callId=str(i),tool='publish',arguments={'source':str(i),'final':final}))

class ToolLoop(unittest.TestCase):
    def test_receipt_sent_before_agent_can_continue(self):
        inst=Playback([start,publish(1),publish(2),publish(3,True),end])
        self.assertFalse(inst.sent)
        seen=[]
        def commit(args,stamp):
            i=int(args['source'])
            self.assertEqual(len(inst.sent),i)
            if i>1:
                result=inst.sent[-1]['result']
                self.assertEqual(result['success'],i==3)
                self.assertEqual(json.loads(result['contentItems'][0]['text'])['revision'],i-1)
            return dict(ok=i!=1,finished=args['final'],revision=i)
        inst.run('lesson',commit,lambda:seen.append(1))
        self.assertEqual(seen,[1])
        self.assertEqual(inst.sent[0]['method'],'turn/start')
        self.assertEqual(inst.report['status'],'completed')
        self.assertEqual(len(inst.sent),4)

    def test_no_cross_thread_or_duplicate_mounts(self):
        outputs=[]
        inst=Playback([start,publish(1,thread='other'),publish(1),publish(1)])
        def commit(args,stamp):
            outputs.append(args['source'])
            return {'ok':True}
        with self.assertRaisesRegex(RuntimeError,'UNEXPECTED_TOOL'):
            inst.run('lesson',commit,lambda:None)
        self.assertEqual(outputs,['1'])

    def test_never_claim_final_for_a_draft(self):
        inst=Playback([start,publish(1),end])
        with self.assertRaisesRegex(RuntimeError,'NO_FINAL_REVISION'):
            inst.run('lesson',lambda a,t:dict(ok=True),lambda:None)

    def test_tool_limit(self):
        inst=Playback([start,*[publish(i) for i in range(6)]])
        with self.assertRaisesRegex(RuntimeError,'PUBLISH_LIMIT'):
            inst.run('lesson',lambda a,t:dict(ok=False),lambda:None)
        self.assertEqual(len(inst.sent),6)

class ProviderTests(unittest.TestCase):
    def test_flash_only_changes_child_configuration(self):
        import os
        import tomllib
        from codex_live_loop import provider_route,FLASH_MODEL,FLASH_PROVIDER,FLASH_ENV
        before=os.environ.get(FLASH_ENV)
        argv,name,model=provider_route('deepseek',None,None,13445)
        self.assertEqual((name,model),(FLASH_PROVIDER,FLASH_MODEL))
        self.assertEqual(argv[:2],['codex','-c'])
        cfg=tomllib.loads(argv[2])['model_providers'][name]
        self.assertEqual(cfg['base_url'],'http://127.0.0.1:13445/v1')
        self.assertEqual(cfg['wire_api'],'responses')
        self.assertFalse(cfg['requires_openai_auth'])
        self.assertEqual(cfg['env_key'],FLASH_ENV)
        self.assertEqual(os.environ.get(FLASH_ENV),before)
        self.assertEqual(provider_route('openai','x','ultrafast',None),(['codex'],'openai','x'))

    def test_never_fallback_to_openai(self):
        from codex_live_loop import provider_route
        for args in [('deepseek','gpt','priority',13445),('deepseek','other',None,13445),
                     ('deepseek',None,'ultrafast',13445),('deepseek',None,None,0),('typo',None,None,13445)]:
            with self.assertRaises(ValueError):provider_route(*args)
        switched={'method':'model/rerouted','params':{'threadId':'owner','turnId':'turn'}}
        with self.assertRaisesRegex(RuntimeError,'UNEXPECTED_MODEL_REROUTE'):
            Playback([start,switched,end]).run('lesson',None,None)

class RepeatedTurns(unittest.TestCase):
    def test_same_thread_new_turn_new_receipt(self):
        later={'id':5,'result':{'turn':{'id':'b'}}}
        proposal=publish(2,True)
        proposal['params']['turnId']='b'
        ended={'method':'turn/completed','params':{'threadId':'owner','turn':{'id':'b','status':'completed'}}}
        inst=Playback([start,publish(1,True),end,later,proposal,ended])
        records=[{},{}]
        starts=[]
        for i,r in enumerate(records):
            inst.run(str(i),lambda args,t:dict(ok=True,finished=True),lambda:starts.append(i),turn_report=r)
        self.assertEqual(starts,[0,1])
        self.assertEqual([r['status'] for r in records],['completed','completed'])
        self.assertEqual([m['id'] for m in inst.sent if m.get('method')=='turn/start'],[4,5])
        self.assertEqual({m['params']['threadId'] for m in inst.sent if m.get('method')=='turn/start'},{'owner'})

class RegionFinalReceiptTests(unittest.TestCase):
    def test_extra_tool_request_after_a_committed_turn_never_replaces_the_card(self):
        loop=Playback([start,publish(1,True),publish(2,True),end])
        report={}
        mounted=[]
        def commit(args,stamp):
            mounted.append(args['source'])
            report['final_revision']=1
            return dict(ok=True,finished=True)
        loop.run('lesson',commit,lambda:None,turn_report=report)
        self.assertEqual(mounted,['1'])
        self.assertFalse(loop.sent[-1]['result']['success'])
        self.assertEqual((report['status'],report['late_publishes']),('completed',1))
