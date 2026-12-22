"""No provider, Android or credentials. Test selection and stopping, never aesthetic grades."""
from pathlib import Path
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch
import os
import sys

import agent_loop
import flow
import mdx_screen
import loop_feedback

sys.path.insert(0, str(Path(__file__).resolve().parent.parent/'live-voice-edit'))
import ui_agent


class LoopTests(TestCase):
    def setUp(self):
        self.event = dict(event="desktop", context={'language':'zh-CN'}, answers=[{'answer':'XYZ_TASK'}])
        self.model = Mock(MODEL='gpt-oss-120b')
        self.runtime = SimpleNamespace(provider=self.model, source_ok=ui_agent.source_ok, Result=ui_agent.Result)
        self.current = True
        self.checked = Mock(return_value={'ok':True, 'issue':''})
        self.observed = Mock()
        self.editor = mdx_screen.MDXModel(self.runtime, 'fictional')
        self.compiler = Mock(side_effect=lambda doc,*_: (None, 'MDX_PARSE L1:2') if 'bad' in doc
                             else ('TSX:' + doc, ''))

    def perform(self, *responses):
        self.model.complete.side_effect = [
            s if isinstance(s,Exception) else (s,dict(request_ns=1,completion_ns=1100001))
            for s in responses]
        with patch.object(mdx_screen, 'compile_screen', side_effect=self.compiler), \
             patch.object(self.editor, 'reviewed_home', side_effect=AssertionError('No external review')), \
             patch.object(self.editor, 'run', side_effect=AssertionError('No other edit path')):
            screen = flow.ScreenEditor(self.runtime, None, self.checked, mdx=self.editor, quality='loop')
            return screen.run(self.event,work=None,is_current=lambda:self.current,observe=self.observed)

    def test_visual_is_a_component_and_only_the_combined_page_is_checked(self):
        doc='<Stack grow><Now/><AppMenu/><Artwork/></Stack>'
        r=self.perform('export function Artwork(){return null}',doc)
        self.assertEqual(r.source,'TSX:export function Artwork(){return null}\n\n'+doc)
        self.compiler.assert_called_once()
        self.assertEqual(self.compiler.call_args.args[0],'export function Artwork(){return null}\n\n'+doc)
        self.assertEqual(self.model.complete.call_count,2)
        self.assertEqual([x['action'] for x in r.rounds],['design','compose'])
        messages=self.model.complete.call_args.args[1]['messages']
        self.assertEqual(messages[-2]['content'],'export function Artwork(){return null}')
        self.assertIn('XYZ_TASK',messages[-3]['content'])
        self.assertNotIn('XYZ_TASK',messages[0]['content'])
        self.assertNotIn('手冲',r.source)
        self.assertIn('手冲',messages[2]['content'])
        self.assertNotIn('fictional',str(messages))

    def test_repair_has_document_and_automated_diagnostics(self):
        r=self.perform('plan','bad1','improved')
        self.assertEqual((r.source,r.stop),('TSX:plan\n\nimproved','accepted'))
        self.assertEqual(self.model.complete.call_args.args[1]['messages'][-2]['content'],'plan\n\nbad1')
        self.assertIn('MDX_PARSE',self.model.complete.call_args.args[1]['messages'][-1]['content'])
        self.assertEqual([v['action'] for v in r.rounds],['design','compose','repair'])
        self.assertEqual(self.observed.call_count,3)

    def test_reuse_exact_code(self):
        r=self.perform('plan','A','A')
        self.assertEqual(r.source,'TSX:plan\n\nA')
        self.assertTrue(self.observed.call_args.args[1]['reused_check'])
        self.compiler.assert_called_once()

    def test_failed_polish_retains_the_checked_page(self):
        r=self.perform('plan','ok','bad2')
        self.assertEqual((r.source,r.stop),('TSX:plan\n\nok','retained'))
        self.assertEqual(len(r.rounds),3)

    def test_reject_invalid_after_three(self):
        r=self.perform('plan','bad2','bad3')
        self.assertEqual((r.source,r.stop),(None,'rejected'))
        self.assertEqual(self.model.complete.call_count,3)

    def test_no_postprocessor_in_fallback(self):
        self.checked.return_value={'ok':True,'issue':'','prepared':'changed'}
        r=self.perform('ok','again','third')
        self.assertIsNone(r.source)
        self.assertEqual(r.stop,'rejected')

    def test_position_hint_decodes_utf16(self):
        hints=loop_feedback.syntax('TS7006 L1:5 参数', '🌱  item => value')
        self.assertIn('item',hints[0])
        self.assertNotIn('value',hints[0])

    def test_stale_revokes_prior_draft(self):
        def observer(*_):
            if self.model.complete.call_count==2:
                self.current=False
        self.observed.side_effect=observer
        r=self.perform('plan','edited')
        self.assertEqual((r.stop,r.source),('superseded',None))
        self.assertEqual(self.model.complete.call_count,2)

    def test_cold_rate_limit_cannot_restart(self):
        r=self.perform(RuntimeError('CEREBRAS_429_limit'))
        self.assertEqual((r.stop,r.source),('unavailable',None))
        self.assertEqual(self.model.complete.call_count,1)

    def test_after_rate_limit_no_new_model(self):
        r=self.perform('plan','draft',RuntimeError('CEREBRAS_429_limit'))
        self.assertEqual((r.stop,r.source),('retained','TSX:plan\n\ndraft'))
        self.assertEqual(self.model.complete.call_count,3)
        self.assertEqual(len({c.kwargs['deadline'] for c in self.model.complete.call_args_list}),1)

    def test_only_gptoss_mdx_opt_in(self):
        with self.assertRaises(ValueError),flow.edit_session('agy',quality='loop'):
            self.fail('wrong provider')
        read,write=os.pipe()
        with os.fdopen(write,'wb') as stream:
            stream.write(b'fictional\n')
        with patch.object(ui_agent,'Checker'),flow.edit_session('gpt-oss-120b',read,quality='loop') as session:
            self.assertEqual(session.quality,'loop')

    def test_strictly_equivalent_type_annotations_only(self):
        import time
        self.assertTrue(loop_feedback.equivalent(
            "const f=(n)=>n*2", "const f=(n:number)=>n*2",time.monotonic()+4))
        self.assertFalse(loop_feedback.equivalent(
            "const f=(n)=>n*2", "const f=(n:number)=>n*3",time.monotonic()+4))

    def test_guide_and_study_do_not_contain_test_questions(self):
        import json
        prompts=agent_loop.prompts()
        self.assertNotIn('手冲',prompts['repair'])
        self.assertNotIn('export function usePage',prompts['design'])
        cases=json.loads((flow.HERE.parent/'live-skydive-avd/loop-new-cases.json').read_text())
        for case in cases:
            for prompt in prompts.values():
                self.assertNotIn(case['request'],prompt)
                self.assertNotIn(case['test'],prompt)
