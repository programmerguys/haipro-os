"""Local protocol tests. No connection to a model in these tests."""
import http.client
import io
import json
import unittest
from unittest.mock import patch

import flash_direct as link


class Sample(io.BytesIO):
    status=200
    def getheader(self,key,default=None):
        if key=='Content-Type':return 'text/event-stream'
        return default


class Upstream:
    def __init__(self,*args,**kwargs):
        self.calls=[]
        self.sock=None

    def connect(self):self.sock=True
    def close(self):self.sock=None

    def request(self,m,path,body,headers):
        self.calls.append((m,path,json.loads(body),headers.copy()))

    def getresponse(self):
        return Sample(b'data: {"type":"response.created","response":{"model":"deepseek-flash"}}\n\n'
                      b'data: {"type":"response.output_item.added","item":{"type":"function_call"}}\n\n'
                      b'data: {"type":"response.function_call_arguments.delta","delta":"partial source"}\n\n'
                      b'data: {"type":"response.completed","response":{"model":"deepseek-flash","usage":{"input_tokens":123,"output_tokens":45}}}\n\n')


class FlashTransportTest(unittest.TestCase):
    def test_nothing_sent_before_post_and_only_model_alias_changes(self):
        audit=[]
        sample=dict(model=link.FLASH_MODEL,stream=True,reasoning={'effort':'none'},input='test lesson')
        upstream=Upstream()
        with patch.object(link.http.client,'HTTPSConnection',return_value=upstream) as connect:
            with link.warm_flash('session-credential',audit) as (port,access):
                connect.assert_called_once_with('api.deepseek.com',timeout=45)
                self.assertTrue(upstream.sock)
                self.assertEqual(upstream.calls,[])
                def send(token,path,doc):
                    client=http.client.HTTPConnection('127.0.0.1',port,timeout=2)
                    try:
                        client.request('POST',path,json.dumps(doc),headers={'Authorization':'Bearer '+token})
                        result=client.getresponse()
                        result.read()
                        return result.status
                    finally:client.close()
                self.assertEqual(send('wrong','/v1/responses',sample),403)
                self.assertEqual(send(access,'/v1/other',sample),403)
                self.assertEqual(send(access,'/v1/responses',{**sample,'model':'other'}),400)
                self.assertEqual(send(access,'/v1/responses',{**sample,'reasoning':{}}),400)
                self.assertEqual(upstream.calls,[])
                for _ in range(2):self.assertEqual(send(access,'/v1/responses',sample),200)
                self.assertEqual(len(upstream.calls),2)
                for method,path,body,headers in upstream.calls:
                    self.assertEqual((method,path),('POST','/v1/responses'))
                    self.assertEqual(body,{**sample,'model':'deepseek-flash'})
                    self.assertEqual(headers['Authorization'],'Bearer session-credential')
        self.assertIsNone(upstream.sock)
        self.assertEqual(len(audit),2)
        for row in audit:
            self.assertIn('first_delta_ns',row)
            self.assertEqual(row['reported'],'deepseek-flash')
            self.assertEqual(row['output'],45)
        summary=json.dumps(audit)
        for x in ['partial source','test lesson','session-credential',access]:self.assertNotIn(x,summary)

    def test_wrong_response_never_treated_as_verified(self):
        for line in (b'data: {"response":{"model":"unrelated"}}',
                     b'data: {"type":"response.completed","response":{}}'):
            with self.assertRaises(ValueError):link.observe(line,{})

    def test_publish_prefixes_reach_consumer_without_changing_bytes_or_journal(self):
        args=json.dumps({'source':'真实改动\n<Text>增量</Text>','final':True})
        pieces=[args[:14],args[14:27],args[27:]]
        events=[dict(type='response.created',response=dict(model=link.MODEL)),
                dict(type='response.output_item.added',output_index=0,
                     item=dict(type='function_call',id='fc_a',name='publish',arguments=''))]
        events.extend(dict(type='response.function_call_arguments.delta',output_index=0,
                           item_id='fc_a',delta=part) for part in pieces)
        events.extend([dict(type='response.function_call_arguments.done',item_id='fc_a',arguments=args),
                       dict(type='response.output_item.done',output_index=0,
                            item=dict(type='function_call',id='fc_a',name='publish',arguments=args)),
                       dict(type='response.completed',response=dict(model=link.MODEL))])
        body=b''.join(b'data: '+json.dumps(e).encode()+b'\n\n' for e in events)
        audit=[]
        seen=[]
        def enqueue(row,raw):
            seen.append((row,raw,row.get('done_ns')))
        upstream=Upstream()
        upstream.getresponse=lambda:Sample(body)
        sample=dict(model=link.FLASH_MODEL,stream=True,reasoning={'effort':'none'})
        with patch.object(link.http.client,'HTTPSConnection',return_value=upstream):
            with link.warm_flash('test-session',audit,on_delta=enqueue) as (port,access):
                client=http.client.HTTPConnection('127.0.0.1',port,timeout=2)
                try:
                    for _ in range(2):
                        client.request('POST','/v1/responses',json.dumps(sample),
                                       headers={'Authorization':'Bearer '+access})
                        self.assertEqual(client.getresponse().read(),body)
                finally:client.close()
        self.assertEqual(len(audit),2)
        self.assertEqual(len(seen),6)
        for i,(row,raw,finished) in enumerate(seen):
            self.assertIs(row,audit[i//3])
            self.assertIsNone(finished)
            self.assertEqual(raw,''.join(pieces[:i%3+1]))
        for forbidden in ['真实改动','source','fc_a','test-session',access]:
            self.assertNotIn(forbidden,json.dumps(audit,ensure_ascii=False))

    def test_only_verified_publish_deltas_are_delivered(self):
        seen=[]
        def stream(**fields):
            return link._PublishStream(json.dumps(fields),lambda row,raw:seen.append(raw))
        row={'outputs':[]}
        def feed(kind,**fields):
            event={'type':'response.'+kind,**fields}
            link.observe(b'data: '+json.dumps(event).encode(),row,watch)
        watch=stream()
        feed('output_item.added',item=dict(type='function_call',id='p',name='publish'))
        feed('function_call_arguments.delta',item_id='p',delta='1')
        self.assertEqual(seen,[])
        feed('created',response=dict(model=link.MODEL))
        feed('output_item.added',item=dict(type='function_call',id='x',name='other'))
        feed('function_call_arguments.delta',item_id='x',delta='other')
        feed('function_call_arguments.delta',item_id='p',delta='2')
        feed('function_call_arguments.delta',item_id='?unknown',delta='wrong')
        feed('function_call_arguments.delta',delta='ambiguous')
        feed('output_item.added',item=dict(type='message',id='m'))
        feed('output_text.delta',item_id='m',delta='OK')
        self.assertEqual(seen,['12'])
        watch=stream()
        feed('output_item.added',item=dict(type='function_call'))
        feed('function_call_arguments.delta',delta='a')
        self.assertEqual(seen,['12'])
        feed('function_call_arguments.delta',name='publish',delta='b')
        feed('function_call_arguments.done',name='publish')
        self.assertEqual(seen,['12','ab'])
        watch=stream(tools=[dict(type='function',name='publish')])
        feed('output_item.added',item=dict(type='function_call'))
        feed('function_call_arguments.delta',delta='first')
        feed('output_item.done',item=dict(type='function_call',name='publish'))
        feed('function_call_arguments.delta',delta='late')
        self.assertEqual(seen,['12','ab','first'])

    def test_failed_previews_do_not_cut_off_the_tool_and_errors_do_not_echo_input(self):
        def failed(row,raw):raise RuntimeError('no preview for '+raw)
        upstream=Upstream()
        sample=dict(model=link.FLASH_MODEL,stream=True,reasoning={'effort':'none'},
                    tools=[dict(type='function',name='publish')])
        original=upstream.getresponse().read()
        audit=[]
        with patch.object(link.http.client,'HTTPSConnection',return_value=upstream):
            with link.warm_flash('test-session',audit,on_delta=failed) as (port,access):
                client=http.client.HTTPConnection('127.0.0.1',port,timeout=2)
                def send():
                    client.request('POST','/v1/responses',json.dumps(sample),
                                   headers={'Authorization':'Bearer '+access})
                    response=client.getresponse()
                    return response.status,response.read()
                try:
                    self.assertEqual(send(),(200,original))
                    with patch.object(upstream,'getresponse',side_effect=OSError('private error')):
                        status,body=send()
                        self.assertEqual(status,502)
                        self.assertNotIn(b'private error',body)
                finally:client.close()
        self.assertEqual(audit[0]['observer_error_type'],'RuntimeError')
        self.assertIn('done_ns',audit[0])
        self.assertTrue(audit[1]['interrupted'])
        self.assertEqual(audit[1]['error_type'],'OSError')
        self.assertNotIn('partial source',json.dumps(audit))
        self.assertNotIn('private error',json.dumps(audit))

    def test_source_prefix_handles_every_split(self):
        text='中文 🕛\n\t\\"/\\uDEAD \r\b\f\0 </Text>\\'
        for ascii_only in [True,False]:
            for fields in [dict(source=text,final=True),
                           dict(final=False,other={'source':'nested'},source=text)]:
                raw=' \r\n '+json.dumps(fields,ensure_ascii=ascii_only)
                before=''
                for end in range(len(raw)+1):
                    prefix=link.source_prefix(raw[:end])
                    self.assertTrue(prefix.startswith(before))
                    self.assertTrue(text.startswith(prefix))
                    self.assertEqual(prefix,prefix.encode().decode())
                    before=prefix
                self.assertEqual(before,text)
        for wrong in ('',None,'[]','{"source":2}','{"inner":{"source":"x"}}',
                      '{"final":"\\"source\\": \\"oops\\""}'):
            self.assertEqual(link.source_prefix(wrong),'')
        self.assertEqual(link.source_prefix(r'{"source":"x\uD83D\uDD5'), 'x')
        self.assertEqual(link.source_prefix(r'{"source":"x\uD83D\uDD5B'), 'x🕛')
