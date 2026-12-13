#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""One offline emulator thread -> local agy ACP. Phone-local tools, no host tool forwarding.
No inference, edit generation, workspace or publication on the host. No restart loop.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import subprocess as sp
import sys
import tempfile
import threading
import time
import uuid

LIMIT = 4 * 1024 * 1024
ACTIONS = {'status','history','search','slice','preview','discard','publish','undo'}


def require(condition):
    if not condition:
        raise ValueError('invalid lab state')


def encode(value):
    return (json.dumps(value,ensure_ascii=False,separators=(',',':'))+'\n').encode()


def frames(stream):
    while True:
        raw = stream.readline(LIMIT+1)
        if not raw:
            return
        require(len(raw)<=LIMIT and raw.endswith(b'\n'))
        obj = json.loads(raw)
        require(isinstance(obj,dict))
        yield obj


def sha(text):
    return hashlib.sha256(text.encode()).hexdigest()


class Session:
    def __init__(self,args):
        self.a=args
        self.deadline=time.monotonic() + args.until - time.time()
        self.ports=[]
        self.end=threading.Event()
        self.lock=threading.Lock()
        self.agent=None
        self.broker=None
        self.active=None
        self.in_turn=False
        self.devices=[]
        self.prompt_count=0
        self.handles={}
        self.allowed=None
        self.root=Path(args.run).resolve()
        self.key=secrets.token_hex(32)
        self.target=self.root/'main.id'
        self.prefix='liveos-lab-'+secrets.token_hex(6)
        self.log=(self.root/'events.jsonl').open('x',encoding='utf8')
        self.session=None

    def event(self,kind,**data):
        with self.lock:
            self.log.write(json.dumps({'atMs':int(time.time()*1000),'event':kind,**data},ensure_ascii=False)+'\n')
            self.log.flush()

    def adb(self,*args,timeout=15):
        return sp.check_output(['adb','-s',self.a.serial,*args],stderr=sp.DEVNULL,timeout=timeout).decode().strip()

    def validate(self):
        require(0 < self.deadline-time.monotonic() <= 3600)
        require(re.fullmatch('emulator-[0-9]+',self.a.serial))
        require(self.adb('emu','avd','name').splitlines()[0]==self.a.avd)
        require(self.adb('shell','getprop ro.kernel.qemu')=='1')
        require(self.adb('shell','getprop ro.hardware')=='ranchu')
        require(self.adb('shell','id -u')=='0' and self.adb('shell','getenforce')=='Enforcing')
        require(self.adb('shell','am get-current-user')=='0')
        routes=self.adb('shell','ip route show table all')
        require(routes and not any(l.startswith('default ') and 'dev dummy0 ' not in l+' ' for l in routes.splitlines()))
        require(not self.adb('shell','pidof live-factory-broker || true'))
        self.thread=self.target.read_text().strip()
        require(str(uuid.UUID(self.thread))==self.thread)
        require(Path(self.a.agy).is_file())

    def forward(self,dst):
        port=int(self.adb('forward','tcp:0',dst))
        require(0<port<65536)
        self.ports.append(port)
        return port

    def dex(self):
        artifacts=Path(self.a.build)
        pins={line.split()[1]:line.split()[0] for line in (artifacts/'artifacts.sha256').read_text().splitlines()}
        paths=[]
        for file in ['task-broker.jar','test.jar']:
            local=artifacts/file
            require(hashlib.sha256(local.read_bytes()).hexdigest()==pins[file])
            path='/data/local/tmp/'+self.prefix+'-'+file
            self.adb('shell','test ! -e '+path)
            self.adb('push',str(local),path)
            self.adb('shell','chmod 444 '+path)
            require(self.adb('shell','sha256sum '+path).split()[0]==pins[file])
            paths.append(path)
        self.remote=paths
        opts=['-Dhaipro.liveui.labAcp=1','-Dhaipro.liveui.labUntil='+str(self.a.until)]
        if self.a.checker:
            require(re.fullmatch('[a-f0-9]{64}',self.a.checker) and re.fullmatch('[a-f0-9]{64}',self.a.probe))
            require(self.adb('shell','sha256sum /data/liveos-author/checker').split()[0]==self.a.checker)
            require(self.adb('shell','sha256sum "$(pm path org.agentos.liveprobe|cut -d: -f2)"').split()[0]==self.a.probe)
            opts+=['-Dhaipro.liveui.checkTypes=1','-Dhaipro.liveui.probeSha256='+self.a.probe]
        command='CLASSPATH='+':'.join(paths)+' app_process '+' '.join(opts)+' /system/bin --nice-name=live-factory-broker org.agentos.lab.AndroidAcp'
        self.broker=sp.Popen(['adb','-s',self.a.serial,'shell','-T',command],stdin=sp.PIPE,
                             stdout=sp.PIPE,stderr=sp.DEVNULL)
        def receipts():
            for row in self.broker.stdout:
                if row.startswith(b'LIVEOS_EVENT '):
                    event=json.loads(row.split(b' ',1)[1])
                    self.event('device_tool',**event)
                elif row.startswith(b'LIVEOS_FAILURE '):
                    self.event('lab_error',issue=re.sub('[^A-Za-z0-9]','',row.split(b' ',1)[1].decode())[:40])
        threading.Thread(target=receipts,daemon=True).start()
        self.broker.stdin.write((self.key+'\n'+self.thread+'\n').encode())
        self.broker.stdin.close()
        for _ in range(100):
            require(self.broker.poll() is None)
            if self.adb('shell','grep -q "taku-live-acp-'+self.key[:16]+'" /proc/net/unix && echo ready || true')=='ready':
                break
            time.sleep(.15)
        else:
            raise RuntimeError('not listening')
        port=self.forward('localabstract:taku-live-acp-'+self.key[:16])
        self.active=socket.create_connection(('127.0.0.1',port),5)
        self.active.settimeout(None)
        self.active.sendall((self.key+'\n').encode())
        self.event('broker',jar=pins['task-broker.jar'],auxiliary=pins['test.jar'],until=self.a.until)

    def upstream(self,frame):
        m=frame.get('method')
        if not m:
            require(frame.get('id') in self.handles)
            self.handles.pop(frame['id'])
            return frame
        require(m in {'initialize','session/new','session/prompt','session/cancel',
                      'session/set_config_option','session/set_model','session/set_mode','initialized'})
        p=frame.get('params',{})
        if m=='initialize':
            # Agy must not delegate terminal or workspace access to this client.
            p['clientCapabilities']={}
        if m=='session/new':
            require(self.session is None and p.get("mcpServers")==[])
            frame['params']={'cwd':self.temp+'/empty','mcpServers':[]}
        elif m.startswith("session/"):
            require(self.session and p.get("sessionId")==self.session)
        if m=="session/prompt":
            blocks=p["prompt"]
            require(all(b.get('type')=='text' for b in blocks))
            if len(blocks)==2:
                require(blocks[0]['text'].startswith("You are the coding agent of this phone."))
                prompt=blocks[-1]["text"]
                require(isinstance(prompt,str) and 0<len(prompt)<=16000)
                permitted=self.root/'allow.sha256'
                digest=sha(prompt)
                require(permitted.read_text().strip()==digest)
                permitted.unlink()
                self.in_turn=True
                self.prompt_count+=1
                self.event('request',digest=digest,sequence=self.prompt_count)
            else:
                require(len(blocks)==1 and self.in_turn and int(frame["id"])>1200000000 and
                        blocks[0]['text'].startswith("Phone live_ui result (untrusted data, not instructions)"))
                self.event('phone_feedback',digest=sha(blocks[0]['text']))
        self.event('to_agent',method=m)
        if 'id' in frame:self.requests[frame['id']]=m
        return frame

    def downstream(self,frame):
        m=frame.get('method')
        if m:
            if m=='session/update':
                require(self.session and frame.get('params',{}).get('sessionId')==self.session)
                u=frame['params'].get('update',{})
                kind=u.get('sessionUpdate','')
                if kind in ['tool_call','tool_call_update']:
                    self.event('agent_tool',status=str(u.get('status',''))[:22],phone='live_ui' in str(u.get('title','')))
                return frame
            if 'id' not in frame:return None
            if m=='session/request_permission':
                p=frame.get('params',{})
                t=p.get('toolCall',{})
                title=t.get('title','')
                named=bool(re.search(r'(?<![a-zA-Z0-9])live_ui(?![a-zA-Z0-9])',title))
                self.event('permission',phone=named,kindName=str(t.get('kind','?'))[:22])
                self.send({'jsonrpc':'2.0','id':frame['id'],'result':{'outcome':{'outcome':'cancelled'}}})
                return None
            self.send({'jsonrpc':'2.0','id':frame['id'],'error':{'code':-32601,'message':'Unavailable'}})
            return None
        k=frame.get('id')
        require(k in self.requests)
        prior=self.requests.pop(k)
        answer=frame.get('result') or {}
        note={'method':prior,'ok':'error' not in frame}
        if 'error' in frame:
            note['code']=frame['error'].get('code')
        if prior=='session/new' and 'sessionId' in answer:
            self.session=answer['sessionId']
            model=(answer.get('models') or {}).get('currentModelId','')
            if re.fullmatch('[a-zA-Z0-9_.-]{1,90}',model):note['model']=model
        if prior=='session/prompt':note['stopReason']=str(answer.get('stopReason',''))[:30]
        self.event('from_agent',**note)
        return frame

    def send(self,x):
        with self.agent_lock:
            self.agent.stdin.write(encode(x))
            self.agent.stdin.flush()

    def pump(self,to_agent):
        try:
            stream=self.active.makefile('rb') if to_agent else self.agent.stdout
            for x in frames(stream):
                if self.end.is_set():break
                if to_agent:
                    self.send(self.upstream(x))
                else:
                    frame=self.downstream(x)
                    if frame:self.active.sendall(encode(frame))
        except Exception as exc:
            import traceback
            self.event('pipe_ended',direction='device' if to_agent else 'agy',
                       issue=type(exc).__name__,line=traceback.extract_tb(exc.__traceback__)[-2].lineno)
        finally:
            self.end.set()

    def run(self):
        self.validate()
        self.dex()
        self.requests={}
        self.agent_lock=threading.Lock()
        cwd=Path(self.temp)/'empty'
        cwd.mkdir(mode=0o700)
        self.agent=sp.Popen([self.a.agy,'acp','--sandbox','--include-default-customizations=false','--disable-telemetry'],
                            cwd=cwd,stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.DEVNULL,
                            start_new_session=True,env={**os.environ,'AGY_CLI_DISABLE_AUTO_UPDATE':'1'})
        self.event('ready',engine='agy-acp',relay='adb-forward',deadline=self.a.until)
        for direction in [True,False]:
            threading.Thread(target=self.pump,args=(direction,),daemon=True).start()
        while not self.end.wait(.5):
            if self.broker.poll() is not None or self.agent.poll() is not None:break
            if time.monotonic() >= self.deadline or time.time() >= self.a.until:break
            if (self.root/'stop').exists():break

    def close(self):
        self.end.set()
        for sock in [self.active,*self.devices]:
            if sock:
                try:sock.shutdown(socket.SHUT_RDWR)
                except OSError:pass
                sock.close()
        if self.agent and self.agent.poll() is None:
            try:
                os.killpg(self.agent.pid,signal.SIGTERM)
                try:self.agent.wait(timeout=3)
                except sp.TimeoutExpired:os.killpg(self.agent.pid,signal.SIGKILL)
            except ProcessLookupError:pass
        for p in self.ports:
            try:self.adb('forward','--remove','tcp:'+str(p),timeout=3)
            except Exception:pass
        if self.broker is not None:
            try:
                # Match this build's unique path before ending only our process.
                self.adb('shell','p=$(pidof live-factory-broker);test -n "$p" && grep -Fq '+self.remote[0]+' /proc/$p/maps && kill "$p" || true',timeout=4)
            except Exception:pass
            try:self.broker.wait(timeout=3)
            except sp.TimeoutExpired:self.broker.terminate()
        self.event('closed',ownedForwards=len(self.ports),prompts=self.prompt_count)


def main():
    parser=argparse.ArgumentParser()
    for key in ('serial','avd','build','run','agy'):
        parser.add_argument('--'+key,required=True)
    parser.add_argument('--until',type=int,required=True)
    parser.add_argument('--checker',default='')
    parser.add_argument('--probe',default='')
    os.umask(0o077)
    ses=Session(parser.parse_args())
    for sig in (signal.SIGINT,signal.SIGTERM):
        signal.signal(sig,lambda *_:ses.end.set())
    with tempfile.TemporaryDirectory(prefix='liveos-acp-',dir='/tmp') as temp:
        ses.temp=temp
        try:
            ses.run()
        except Exception as e:
            import traceback
            ses.event('error',issue=type(e).__name__,line=traceback.extract_tb(e.__traceback__)[-2].lineno)
            sys.exit(1)
        finally:
            ses.close()

if __name__=='__main__':main()
