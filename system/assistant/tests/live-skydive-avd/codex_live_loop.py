"""One short-lived personal Codex thread. Only mounted revisions count as feedback."""
import json
import os
import queue
import subprocess
import threading
from time import monotonic,monotonic_ns as ns

PUBLISH=dict(type='function',name='publish',description='Compile and hot apply the full current RN MDX. Receives real Android layout feedback. Fix diagnostics before continuing.',deferLoading=False,
    inputSchema=dict(type='object',properties={'source':{'type':'string'},'final':{'type':'boolean'}},
                     required=['source','final'],additionalProperties=False))


FLASH_PROVIDER='liveos_flash'
FLASH_MODEL='deepseek/deepseek-flash'
FLASH_ENV='LIVEOS_FLASH_SESSION_KEY'


def provider_route(provider,model,tier,port):
    # Only this child sees the temporary provider. The desktop's active
    # provider and all other Codex threads keep their existing settings.
    if provider=='openai':
        return ['codex'], 'openai', model
    if provider!='deepseek' or model not in (None,FLASH_MODEL) or tier is not None:
        raise ValueError('INVALID_FLASH_ROUTE')
    if not isinstance(port,int) or not 1<=port<=65535:
        raise ValueError('FLASH_LOOPBACK_PORT_REQUIRED')
    cfg=('model_providers.'+FLASH_PROVIDER+'={name="LiveOS DeepSeek Flash",'
        f'base_url="http://127.0.0.1:{port}/v1",env_key="{FLASH_ENV}",'
        'wire_api="responses",requires_openai_auth=false,supports_websockets=false,'
        'request_max_retries=0,stream_max_retries=0}')
    return ['codex','-c',cfg], FLASH_PROVIDER, FLASH_MODEL


class LiveCodex:
    def __init__(self,guide,report,*,model=None,tier=None,provider="openai",flash_port=None,flash_key=None,regions=False):
        self.report=report
        self.inbox=queue.Queue()
        cmd,expected,model=provider_route(provider,model,tier,flash_port)
        env=None
        if provider=='deepseek':
            if not flash_key or any(c.isspace() for c in flash_key):
                raise ValueError('FLASH_CREDENTIAL_REQUIRED')
            env={**os.environ,FLASH_ENV:flash_key}
        self.process=subprocess.Popen([*cmd,'app-server','--listen','stdio://'],text=True,env=env,
            stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,bufsize=1)
        self.reader=threading.Thread(target=self.read,daemon=True)
        self.reader.start()
        try:
            self.rpc(1,'initialize',dict(clientInfo=dict(name='liveos_qa',title='LiveOS Android',version='1.1'),
                                         capabilities={'experimentalApi':True}))
            self.send(method='initialized',params={})
            account=self.rpc(2,'account/read',dict(refreshToken=False)).get('account') or {}
            if account.get('type')!='chatgpt' or account.get('workspaceName') not in (None,'','Personal','个人') or not account.get('email'):
                raise RuntimeError('PERSONAL_CODEX_REQUIRED')
            opts=dict(ephemeral=True,environments=[],isolatedDynamicTools=True,
                baseInstructions='You are Codex, editing a live React Native teaching surface. Work solely through the publish tool. Respond to each actual receipt.',
                developerInstructions=guide,dynamicTools=[dict(PUBLISH,
                    description='Stream only changed, named RN MDX fragments via source. One tool call per press. Correct rejected code.') if regions else PUBLISH])
            if provider=='deepseek':opts.update(modelProvider=expected)
            if tier:opts.update(serviceTier=tier)
            if model:opts.update(model=model,allowProviderModelFallback=False)
            started=self.rpc(3,'thread/start',opts)
            if started.get('modelProvider')!=expected or (model and started['model']!=model):
                raise RuntimeError('UNEXPECTED_CODEX_ROUTE')
            if not started.get('isolatedDynamicTools'):raise RuntimeError('CODEX_TOOL_ISOLATION_REQUIRED')
            self.thread=started['thread']['id']
            report['model_provider']=expected
            self.tier=tier
            self.effort="none" if provider=="deepseek" else "low"
            report.update(requested_tier=tier,service_tier=started.get('serviceTier'))
            report.update(model=started['model'],provider='codex app-server',connected_ns=ns(),signals=[])
        except BaseException:
            self.close()
            raise

    def close(self):
        if self.process.poll() is None:
            self.process.terminate()
            try:self.process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=3)
        self.reader.join(timeout=1)
        self.process.stdin.close()
        self.process.stdout.close()

    def send(self,**packet):
        self.process.stdin.write(json.dumps(packet,ensure_ascii=False)+'\n')
        self.process.stdin.flush()

    def read(self):
        try:
            for line in self.process.stdout:
                self.inbox.put((ns(),json.loads(line)))
        finally:self.inbox.put((ns(),None))

    def receive(self,deadline):
        try:stamp,obj=self.inbox.get(timeout=max(.01,deadline-monotonic()))
        except queue.Empty:raise TimeoutError('CODEX_DEADLINE') from None
        if obj is None:raise RuntimeError('CODEX_EOF')
        return stamp,obj

    def rpc(self,i,m,params):
        self.send(id=i,method=m,params=params)
        end=monotonic()+18
        while True:
            _,o=self.receive(end)
            if o.get('id')==i and not o.get('method'):
                if 'error' in o:raise RuntimeError(m+': '+o['error']['message'][:220])
                return o['result']

    def run(self,request,publish,started,timeout=65,*,turn_report=None):
        """Start exactly one turn in the live thread. Never replay a prior call."""
        report=self.report if turn_report is None else turn_report
        report.setdefault('signals',[])
        rpc_id=getattr(self,'last_rpc_id',3)+1
        self.last_rpc_id=rpc_id
        deadline=monotonic()+timeout
        effort=getattr(self,'effort','low')
        report.update(request_ns=ns(),effort=effort)
        self.send(id=rpc_id,method='turn/start',params=dict(threadId=self.thread,effort=effort,
            input=[dict(type='text',text=request,text_elements=[])]))
        active=None
        seen=set()
        done=False
        while True:
            stamp,msg=self.receive(deadline)
            method=msg.get('method')
            p=msg.get('params') or {}
            if msg.get('id')==rpc_id and not method:
                if msg.get('error'):raise RuntimeError('TURN_START: '+msg['error']['message'][:210])
                active=msg['result']['turn']['id']
                report['accepted_ns']=stamp
                continue
            if 'id' in msg and method and method!='item/tool/call':
                self.send(id=msg['id'],error={'code':-32601,'message':'Unsupported app server operation'})
                continue
            if p.get('threadId')!=self.thread:continue
            if method=='model/rerouted':raise RuntimeError('UNEXPECTED_MODEL_REROUTE')
            if method=='item/started' and p.get('turnId')==active:
                kind=p['item'].get('type')
                report['signals'].append([kind,stamp])
                if kind in ('dynamicToolCall','agentMessage') and 'first_output_ns' not in report:
                    report['first_output_ns']=stamp
                    started()
            if method=='item/tool/call':
                if p.get('turnId')!=active or p.get('tool')!='publish' or p.get('callId') in seen:
                    raise RuntimeError('UNEXPECTED_TOOL')
                if len(seen)>=5:raise RuntimeError('PUBLISH_LIMIT')
                seen.add(p['callId'])
                if done:
                    # The active card is already committed. A second tool call
                    # must neither redraw it nor abort the next real gesture.
                    if not report.get('final_revision'):raise RuntimeError('PUBLISH_LIMIT')
                    report['late_publishes']=report.get('late_publishes',0)+1
                    self.send(id=msg['id'],result=dict(success=False,contentItems=[
                        dict(type='inputText',text='Already published. Stop now and reply OK.')]))
                    continue
                if 'first_output_ns' not in report:
                    report['first_output_ns']=stamp
                    started()
                arg=p['arguments']
                if isinstance(arg,str):arg=json.loads(arg)
                result=publish(arg,stamp)
                done=result.get('finished',False)
                self.send(id=msg['id'],result=dict(success=result['ok'],contentItems=[
                    dict(type='inputText',text=json.dumps(result,ensure_ascii=False))]))
            if method=='turn/completed' and p['turn'].get('id')==active:
                report['finished_ns']=stamp
                report['status']=p['turn']['status']
                if report['status']!='completed':
                    raise RuntimeError('TURN_FAILED: '+str((p['turn'].get('error') or {}).get('message',''))[:180])
                if not done:raise RuntimeError('NO_FINAL_REVISION')
                return
