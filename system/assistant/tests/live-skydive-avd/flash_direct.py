"""Ephemeral Responses transport for Codex. Only a warmed official TLS link and
an in-process stream observer. No model content is retained by this adapter.
"""
from contextlib import contextmanager
import http.client
import http.server
import json
import re
import secrets
import threading
from time import monotonic_ns as ns

from codex_live_loop import FLASH_MODEL

HOST='api.deepseek.com'
MODEL='deepseek-flash'

_JSON=json.JSONDecoder()
_SPACE=re.compile(r'[ \t\r\n]*')
_SPECIAL=re.compile(r'\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4})|["\\\x00-\x1f]')
_SURROGATE=re.compile(r'[\ud800-\udfff]')


def source_prefix(raw):
    """Read complete characters of the top-level source string from partial JSON."""
    if not isinstance(raw,str):return ''
    skip=lambda i:_SPACE.match(raw,i).end()
    try:
        i=skip(0)
        if raw[i]!='{':return ''
        while True:
            key,i=_JSON.raw_decode(raw,skip(i+1))
            i=skip(i)
            if not isinstance(key,str) or raw[i]!=':':return ''
            i=skip(i+1)
            if key=='source':
                if raw[i]!='"':return ''
                # A lone slash or an unfinished \u escape is not text yet.
                end=len(raw)
                for m in _SPECIAL.finditer(raw,i+1):
                    if len(m[0])==1:
                        end=m.start()
                        break
                text=json.loads(raw[i:end]+'"')
                # A split UTF-16 pair becomes a scalar only when both halves arrive.
                half=_SURROGATE.search(text)
                return text[:half.start()] if half else text
            _,i=_JSON.raw_decode(raw,i)
            i=skip(i)
            if raw[i]!=',':return ''
    except (IndexError,ValueError,RecursionError):
        return ''


class _PublishStream:
    """Per HTTP response. Keep in-flight arguments out of the timing journal."""
    def __init__(self,payload,on_delta):
        self.on_delta=on_delta
        self.calls=[]
        request=json.loads(payload)
        tools=request.get('tools') or []
        choice=request.get('tool_choice')
        if isinstance(choice,dict) and choice.get('type')=='function':
            tools=[choice]
        # Some streams omit the function name on output_item.added.
        self.only_publish=(isinstance(tools,list) and len(tools)==1 and isinstance(tools[0],dict)
                           and tools[0].get('type')=='function' and tools[0].get('name')=='publish')

    def feed(self,event,row):
        if self.on_delta is None or 'done_ns' in row:return
        kind=event.get('type')
        item=event.get('item') or {}
        if kind=='response.output_item.added':
            if item.get('type')=='function_call':
                self.calls.append(dict(index=event.get('output_index'),id=item.get('id'),
                    name=item.get('name') or event.get('name'),raw=item.get('arguments') or ''))
            return
        if kind not in ('response.function_call_arguments.delta','response.function_call_arguments.done',
                        'response.output_item.done'):return
        index=event.get('output_index')
        uid=event.get('item_id') or item.get('id')
        matches=[c for c in self.calls if (index is None or c['index'] in (None,index))
                 and (uid is None or c['id'] in (None,uid))]
        if len(matches)!=1:return
        call=matches[0]
        if kind=='response.output_item.done':self.calls.remove(call)
        if index is not None:call['index']=index
        if uid is not None:call['id']=uid
        name=event.get('name') or item.get('name')
        if name and call['name'] and name!=call['name']:
            call['name']='conflict'
            return
        call['name']=name or call['name']
        if call['name'] and call['name']!='publish':return
        if kind=='response.function_call_arguments.delta':
            delta=event.get('delta')
            if not isinstance(delta,str) or not delta:return
            call['raw']+=delta
        # If the name is only supplied on a later event, release the buffered
        # prefix once its identity is clear. Never replay a completed delta.
        if not (call['name']=='publish' or self.only_publish) or row.get('reported')!=MODEL:return
        if len(call['raw'])<=call.get('sent',0):return
        call['sent']=len(call['raw'])
        try:self.on_delta(row,call['raw'])
        except Exception as exc:
            # A rejected preview must not interrupt the original Codex stream.
            row['observer_error_type']=type(exc).__name__
            self.on_delta=None


def encode(body):
    data=json.loads(body)
    if data.get('model')!=FLASH_MODEL or data.get('stream') is not True:
        raise ValueError('UNEXPECTED_REQUEST')
    if (data.get('reasoning') or {}).get('effort')!='none':
        raise ValueError('UNEXPECTED_EFFORT')
    data['model']=MODEL
    return json.dumps(data,separators=(',',':'),ensure_ascii=False).encode()


def observe(line,row,stream=None):
    if not line.startswith(b'data:'):return
    raw=line[5:].strip()
    if not raw or raw==b'[DONE]':return
    event=json.loads(raw)
    obj=event.get('response') or {}
    model=obj.get('model')
    if model:
        if model!=MODEL:
            raise ValueError('UNEXPECTED_MODEL')
        row['reported']=model
    kind=event.get('type')
    if kind=='response.output_item.added':
        row['outputs'].append([ns(),event['item']['type']])
    elif kind=='response.function_call_arguments.delta':
        row.setdefault('first_delta_ns',ns())
    elif kind=='response.completed':
        usage=obj.get('usage') or {}
        if row.get('reported')!=MODEL:raise ValueError('UNCONFIRMED_MODEL')
        row.update(done_ns=ns(),input=usage.get('input_tokens'),output=usage.get('output_tokens'),
                   thinking=(usage.get('output_tokens_details') or {}).get('reasoning_tokens'))
    if stream is not None:stream.feed(event,row)


@contextmanager
def warm_flash(key,audit,*,on_delta=None):
    """on_delta(row, raw_arguments) should only enqueue work, never wait for UI."""
    if not key or any(c.isspace() for c in key):raise ValueError('MISSING_KEY')
    access=secrets.token_hex(32)
    conn=http.client.HTTPSConnection(HOST,timeout=45)
    lock=threading.Lock()
    started=ns()
    conn.connect()
    setup=ns()-started
    class Responses(http.server.BaseHTTPRequestHandler):
        protocol_version='HTTP/1.1'
        def log_message(self,*args):pass
        def do_POST(self):
            arrived=ns()
            if self.path!='/v1/responses' or not secrets.compare_digest(self.headers.get('Authorization',''),'Bearer '+access):
                self.send_error(403)
                return
            try:
                size=int(self.headers.get('Content-Length','0'))
                if not 0<size<=1024*1024:raise ValueError('UNEXPECTED_LENGTH')
                payload=encode(self.rfile.read(size))
            except (TypeError,AttributeError,ValueError):
                self.send_error(400)
                return
            with lock:
                row=dict(model=FLASH_MODEL,start_ns=arrived,tls_ns=setup,preconnected=conn.sock is not None,
                         reasoning_effort='none',outputs=[])
                audit.append(row)
                sent=False
                try:
                    stream=_PublishStream(payload,on_delta) if on_delta is not None else None
                    conn.request('POST',self.path,payload,headers={'Content-Type':'application/json',
                        'Authorization':'Bearer '+key,'Accept':'text/event-stream'})
                    row['sent_ns']=ns()
                    res=conn.getresponse()
                    row.update(headers_ns=ns(),http=res.status)
                    if res.status!=200 or not res.getheader('Content-Type','').startswith('text/event-stream'):
                        conn.close()
                        self.send_error(res.status if res.status>=400 else 502)
                        return
                    self.send_response(200)
                    self.send_header('Content-Type','text/event-stream')
                    self.send_header('Transfer-Encoding','chunked')
                    self.end_headers()
                    sent=True
                    for line in res:
                        observe(line,row,stream)
                        self.wfile.write(('%X\r\n'%len(line)).encode()+line+b'\r\n')
                    self.wfile.write(b'0\r\n\r\n')
                except (OSError,ValueError,http.client.HTTPException,KeyError,TypeError) as exc:
                    row['interrupted']=True
                    row['error_type']=type(exc).__name__
                    conn.close()
                    self.close_connection=True
                    if not sent:self.send_error(502)
    try:
        with http.server.ThreadingHTTPServer(('127.0.0.1',0),Responses) as server:
            thread=threading.Thread(target=server.serve_forever,args=(.05,),daemon=True)
            thread.start()
            try:yield server.server_port,access
            finally:
                server.shutdown()
                thread.join(timeout=1)
    finally:conn.close()
