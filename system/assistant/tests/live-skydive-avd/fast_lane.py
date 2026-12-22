"""Local split transport and elapsedRealtime clock sampling on the dedicated QA AVD."""
import hashlib
import json
import re
import socket
import struct
from threading import Condition, Thread, Event
from time import monotonic, monotonic_ns as ns
import float_runtime as f


class FastLane:
    def __init__(self, current, evidence):
        self.current=current
        self.events=evidence
        self.done=Event()
        self.condition=Condition()
        self.closed=False
        self.failure=''
        self.port=None
        self.conn=None
        self.healthy_until=0
        self.selection=None
        self.threads=[]
        f.target()
        f.guard(current(),'SCREEN_CHANGED')
        name=f.read('fast-socket',raw=True)
        f.guard(re.fullmatch(r'livefloat_[0-9a-f]{32}',name),'MISSING_LANE')
        try:
            port=f.adc('forward','tcp:0','localabstract:'+name).decode().strip()
            f.guard(port.isdigit(),'BAD_FORWARD')
            self.port=port
            self.conn=socket.create_connection(('127.0.0.1',int(port)),timeout=4)
            self.conn.settimeout(None)
            self.conn.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)
            self._thread(self._read)
            self.turn_signal=self.wait(lambda e:e['type']=='ready',timeout=3).get('turnSignal') is True
            self.check_current()
            self._thread(self._watch)
        except BaseException:
            self.close()
            raise

    @staticmethod
    def arm():
        f.target()
        f.guard(not f.read('armed',raw=True),'OTHER_SESSION')
        f.write('fast-enable','1')

    def _thread(self,fn):
        t=Thread(target=fn,daemon=True)
        self.threads.append(t)
        t.start()

    def _fail(self,reason):
        with self.condition:
            self.failure=reason
            self.done.set()
            self.condition.notify_all()

    def _read(self):
        try:
            with self.conn.makefile('rb') as lines:
                for line in lines:
                    now=ns()
                    if self.closed:return
                    if len(line)>262144:raise ValueError('EVENT_LIMIT')
                    event=json.loads(line)
                    event['host_ns']=now
                    with self.condition:
                        self.events.append(event)
                        self.condition.notify_all()
                    if event['type']=='error':
                        return self._fail(event.get('reason','FAST_ERROR'))
                    if event['type']=='selection' and self.selection:
                        self.selection(event)
        except (OSError,ValueError,KeyError,RuntimeError) as e:
            if not self.closed:self._fail(type(e).__name__)
        finally:
            if not self.closed:self._fail(self.failure or 'LANE_DISCONNECTED')

    def wait(self,match,start=0,timeout=4):
        end=monotonic()+timeout
        with self.condition:
            while True:
                for i in range(start,len(self.events)):
                    event=self.events[i]
                    if match(event):return event
                start=len(self.events)
                f.guard(not self.failure and not self.closed,self.failure or 'LANE_CLOSED')
                remaining=end-monotonic()
                if remaining<=0:raise TimeoutError('LANE_EVENT_TIMEOUT')
                self.condition.wait(remaining)

    def check_current(self):
        f.guard(self.current(),'STALE_SCREEN')
        self.healthy_until=monotonic()+1.5

    def _watch(self):
        while not self.done.wait(.38):
            try:self.check_current()
            except Exception:
                self._fail('STALE_SCREEN')
                break

    def valid(self):
        if not self.closed and not self.failure and self.healthy_until<monotonic():
            self.check_current()
        return not self.closed and not self.failure

    def model_started(self,slot,turn):
        """One UI-only signal before the first split. No token text or extra inference."""
        if not self.turn_signal:return False
        f.guard(type(slot) is int and 0<=slot<=3 and type(turn) is int and 1<=turn<=1000000,'BAD_TURN')
        f.guard(self.valid(),'STALE_SCREEN')
        self.conn.sendall(struct.pack('>iii',-1,slot,turn))
        return True

    def samples(self,n=12):
        samples=[]
        for _ in range(n):
            start=len(self.events)
            a=ns()
            self.conn.sendall(struct.pack('>I',0))
            e=self.wait(lambda e:e['type']=='clock',start,1.5)
            b=e['host_ns']
            samples.append(dict(host_send=a,device=e['ns'],host_recv=b,rtt_ns=b-a))
        return samples

    def push(self,code,revision):
        f.guard(self.valid(),'STALE_SCREEN')
        digest=hashlib.sha256(code).digest()
        pos=len(self.events)
        self.conn.sendall(struct.pack('>I',len(code))+digest+code)
        event=self.wait(lambda e:e['type']=='tree' and e['tree']['revision']==revision
                        and e['frame']['sha256']==digest.hex(),pos,6)
        return digest.hex(),event['tree'],event['frame']

    def close(self):
        if self.closed:return
        self.closed=True
        self.done.set()
        with self.condition:self.condition.notify_all()
        try:
            if self.conn:
                try:self.conn.shutdown(socket.SHUT_RDWR)
                except OSError:pass
                self.conn.close()
            for t in self.threads:t.join(timeout=2)
        finally:
            if self.port:
                f.adc('forward','--remove','tcp:'+self.port)

