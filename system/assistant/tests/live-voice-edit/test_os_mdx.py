"""Offline tests for generation routing and repair. No provider or device needed."""
import json
import subprocess
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import os_mdx as m


def result(ok, text):
    return SimpleNamespace(returncode=0 if ok else 1, stdout=text if ok else '', stderr='' if ok else text)


class OSRoots(unittest.TestCase):
    def test_live_contract_selection(self):
        requires = {'controls':'toggle(', 'application':'activeTool:', 'lock':'agentLabel:',
                    'assistant':'onSendPrompt(', 'minusone':'scrollProps:'}
        self.assertEqual(set(m.TARGETS), set(requires))
        for name, prop in requires.items():
            with self.subTest(name=name):
                sys = m.prompt_for(name)
                self.assertIn('interface '+m.TARGETS[name], sys)
                self.assertIn(prop,sys)
                self.assertIn('全屏 MDX',sys)
                self.assertIn('## Common',sys)
                self.assertNotIn('props.bottomInset',sys)
                self.assertNotIn('props.openApp(',sys)
                for other in set(m.TARGETS) - {name}:
                    self.assertNotIn('interface '+m.TARGETS[other],sys)

    def test_source_and_native_result_stay_together(self):
        for name in m.TARGETS:
            with self.subTest(name=name), \
                 patch.object(m.provider,'complete',return_value=('```mdx\n# 今天\n```',{})) as provider, \
                 patch.object(m.subprocess,'run',return_value=result(True,'checked code')) as node:
                reply = m.generate(None,name,'请重新设计')
                self.assertEqual(reply['surface'],name)
                self.assertEqual(reply['mdx'],'# 今天')
                self.assertEqual(reply['tsx'],'checked code')
                self.assertTrue(reply['rounds'][0]['accepted'])
                args = provider.call_args.args[1]
                self.assertEqual(args['model'],'gpt-oss-120b')
                self.assertEqual(args['messages'][-1]['content'],'请重新设计')
                self.assertEqual(node.call_args.args[0],['node',str(m.COMPILER),name,'--check'])
                self.assertEqual(node.call_args.kwargs['input'],reply['mdx'])

    def test_repair_is_bounded_and_raw_diagnostics_never_become_telemetry(self):
        errors=[result(False,'MDX_PARSE L3:1\n'),result(False,'TS2339 L3:1 wrongState / TS2322 L9:3')]
        with patch.object(m.provider,'complete',side_effect=[('first',{}),('second',{}),('final',{})]) as model, \
             patch.object(m.subprocess,'run',side_effect=errors+[result(True,'verified')]):
            reply=m.generate(None,'controls','test')
            self.assertEqual(len(reply['rounds']),3)
            self.assertEqual(reply['tsx'],'verified')
            self.assertEqual(reply['mdx'],'final')
            self.assertEqual(reply['rounds'][1]['diagnostics'],['TS2339','TS2322'])
            self.assertNotIn('wrongState',json.dumps(reply['rounds']))
            repair = model.call_args.args[1]['messages']
            self.assertEqual(repair[-2]['content'],'second')
            self.assertIn('wrongState',repair[-1]['content'])
            self.assertEqual(model.call_count,3)

    def test_checker_failure_never_returns_unchecked_code(self):
        for failure,code in [('MDX_TYPECHECK','UNAVAILABLE'),('failure with private details','UNAVAILABLE'),
                             ('TS2322 L9:4','REJECTED')]:
            with self.subTest(failure=failure),patch.object(m.provider,'complete',return_value=('src',{})) as model, \
                 patch.object(m.subprocess,'run',return_value=result(False,failure)):
                with self.assertRaisesRegex(RuntimeError,code) as err:
                    m.generate(None,'assistant','please',max_calls=1)
                self.assertNotIn('private',str(err.exception))
                self.assertEqual(model.call_count,1)

    def test_no_wasted_turns_after_deadline_or_stalled_model(self):
        with patch.object(m.provider,'complete',return_value=('unchanged',{})) as model, \
             patch.object(m.subprocess,'run',return_value=result(False,'MDX_PARSE')) as node:
            with self.assertRaisesRegex(RuntimeError,'NO_PROGRESS'):
                m.generate(None,'application','please')
            self.assertEqual(model.call_count,2)
            self.assertEqual(node.call_count,1)
            node.side_effect=subprocess.TimeoutExpired('node',1)
            with self.assertRaisesRegex(TimeoutError,'DEADLINE'):
                m.generate(None,'lock','please')
            self.assertEqual(model.call_count,3)

    def test_reject_unowned_targets_and_invalid_budget_before_provider(self):
        with patch.object(m.provider,'complete') as send:
            for surface,request,n in [('home','x',1),('onboarding','x',2),('lock','',1),
                                      ('minusone','x',4),('controls','x',True)]:
                with self.assertRaises(ValueError):
                    m.generate(None,surface,request,max_calls=n)
            send.assert_not_called()


if __name__=='__main__':
    unittest.main()
