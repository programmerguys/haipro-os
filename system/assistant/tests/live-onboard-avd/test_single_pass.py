from unittest import TestCase
from unittest.mock import patch, Mock
from types import SimpleNamespace
from pathlib import Path
import sys
import tempfile
import json
import single_pass,flow,mdx_screen
sys.path.insert(0,str(Path(__file__).resolve().parent.parent/'live-voice-edit'))
import ui_agent


class OneCallTests(TestCase):
    def setUp(self):
        self.event={'event':'desktop','context':{'language':'zh-CN'},'answers':[{'answer':'TASK'}]}
        self.provider=Mock()
        self.provider.MODEL="gpt-oss-120b"
        self.provider.complete.return_value=("<Now />",dict(request_ns=110,first_code_ns=115,completion_ns=121))
        self.runtime=SimpleNamespace(Result=ui_agent.Result,source_ok=ui_agent.source_ok,provider=self.provider)
        self.compiler=Mock(return_value=('compiled',''))
        self.checker=Mock(return_value={'ok':True,'issue':''})

    def perform(self,**kw):
        return single_pass.attempt(self.runtime,None,self.event,self.checker,compile_screen=self.compiler,**kw)

    def test_one_reply_no_codex_or_second_chance(self):
        with patch('design_review.review',side_effect=AssertionError("not permitted")):
            result=self.perform()
        self.assertEqual(result.source,'compiled')
        self.assertEqual(result.stop,'accepted')
        self.provider.complete.assert_called_once()
        request=self.provider.complete.call_args.args[1]
        self.assertEqual(request['model'],'gpt-oss-120b')
        self.assertEqual(len(request['messages']),4)
        self.assertIn('TASK',request['messages'][-1]['content'])
        self.assertNotIn('TASK',request['messages'][0]['content'])

    def test_forbids_second_call_using_the_same_record(self):
        times={}
        for i in range(2):
            if not i:single_pass.generate(self.provider,None,self.event,'abc',times,deadline=10)
            else:
                with self.assertRaises(ValueError):
                    single_pass.generate(self.provider,None,self.event,'abc',times,deadline=10)
        self.assertEqual(self.provider.complete.call_count,1)

    def test_rejected_document_never_gets_repaired(self):
        self.compiler.return_value=(None,'MDX_PARSE')
        result=self.perform()
        self.assertEqual(result.stop,'rejected')
        self.assertIsNone(result.source)
        self.provider.complete.assert_called_once()
        self.checker.assert_not_called()

    def test_rejects_checker_rewrites(self):
        self.checker.return_value={'ok':True,'issue':'','prepared':'patched'}
        result=self.perform()
        self.assertIsNone(result.source)
        self.assertEqual(result.stop,'rejected')
        self.provider.complete.assert_called_once()

    def test_stale_before_or_during_execution(self):
        self.assertEqual(self.perform(current=lambda:False).stop,'superseded')
        self.provider.complete.assert_not_called()
        state=[True]
        self.checker.side_effect=lambda *_: (state.clear(),dict(ok=True,issue=''))[1]
        self.assertIsNone(self.perform(current=lambda:bool(state)).source)

    def test_rate_limit_is_one_terminal_attempt(self):
        self.provider.complete.side_effect=RuntimeError("CEREBRAS_429_limit")
        r=self.perform()
        self.assertEqual(r.stop,'unavailable')
        self.assertEqual(r.rounds[0]['failure'],'CEREBRAS_429_limit')
        self.provider.complete.assert_called_once()

    def test_live_routing_does_not_fall_back(self):
        model=mdx_screen.MDXModel(self.runtime,None)
        editor=flow.ScreenEditor(self.runtime,None,self.checker,mdx=model,quality='oneshot')
        with patch.object(model,'single_home',return_value='accepted') as single, \
             patch.object(model,'reviewed_home',side_effect=AssertionError()), \
             patch.object(model,'run',side_effect=AssertionError()),tempfile.TemporaryDirectory() as work:
            self.assertEqual(editor.run(self.event,work=work,is_current=lambda:True),'accepted')
            single.assert_called_once()
        with self.assertRaises(ValueError),flow.edit_session('agy',quality='oneshot'):
            self.fail("wrong provider")

    def test_benchmark_does_not_contain_the_expected_outcomes(self):
        p=Path(__file__).resolve().parent.parent/'live-skydive-avd'
        sys.path.insert(0,str(p))
        cases=[c for path in p.glob('oneshot-*.json') for c in json.loads(path.read_text())]
        self.assertEqual(len(set(c['request'] for c in cases)),len(cases))
        for case in cases:
            self.assertNotIn(case['request'],single_pass.instructions())
            self.assertNotIn(case['test'],single_pass.instructions())

