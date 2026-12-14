import unittest
from unittest.mock import patch
from types import SimpleNamespace
import flow

class InterviewTests(unittest.TestCase):
    def test_empty_and_private(self):
        event = flow.event_for({'oldTopic': 'not part of the experiment', 'lastAnswer':{'answer':'stale'}})
        self.assertEqual(event['context'], {'language':'zh-CN'})
        self.assertEqual(event['answers'], [])
        self.assertEqual(event['event'], 'initialize')
        self.assertNotIn('stale', str(event))
        self.assertNotIn('oldTopic', str(event))

    def test_confirmation_and_revision(self):
        replies = [{'question':'q','answer':'a', 'ignored': True}]
        event = flow.event_for({'answers': replies})
        self.assertEqual(event['answers'],[{'question':'q','answer':'a'}])
        self.assertEqual(event['event'],'answered')
        self.assertEqual(flow.event_for({'answers': replies, 'lastAnswer':{'answer':'未指定'}})['event'],'revised')
        self.assertEqual(flow.event_for({'answers': [], 'lastAnswer':{'answer':'未指定'}})['event'],'initialize')

    def test_inactive_and_stale_discard_before_publishing(self):
        for row in ({'active':False,'revision':2}, {'active':True,'revision':3}):
            with patch.object(flow,'snapshot',return_value=row), patch.object(flow.sp,'run') as push:
                self.assertFalse(flow.publish(2,'source'))
                push.assert_not_called()

    def test_stale_generation_cannot_even_reach_preflight(self):
        with patch.object(flow,'current',side_effect=[True, False]), \
             patch.object(flow.engine,'generate',return_value={'text':'new'}), \
             patch.object(flow.sp,'run') as check, patch.object(flow,'log'):
            self.assertIsNone(flow.compose(flow.event_for({}),2))
            check.assert_not_called()

    def test_preflight_correction_uses_same_empty_profile(self):
        bad = SimpleNamespace(returncode=1,stderr='TSxxxx')
        ok = SimpleNamespace(returncode=0)
        with patch.object(flow,'current',return_value=True), \
             patch.object(flow.engine,'generate',side_effect=[{'text':'one'},{'text':'two'}]) as model, \
             patch.object(flow.sp,'run',side_effect=[bad,ok]), patch.object(flow,'log'):
            self.assertEqual(flow.compose(flow.event_for({}),0),'two')
            self.assertEqual(model.call_args_list[0].args[0],model.call_args_list[1].args[0])
            self.assertIn('TSxxxx',model.call_args_list[1].args[1])

if __name__=='__main__':
    unittest.main()
