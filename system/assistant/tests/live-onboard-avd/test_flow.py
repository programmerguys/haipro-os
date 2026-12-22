import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
from types import SimpleNamespace
import flow

class InterviewTests(unittest.TestCase):
    def setUp(self):
        workspace = TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        work = patch.object(flow, 'WORK', Path(workspace.name))
        work.start()
        self.addCleanup(work.stop)

    def test_visual_rules_across_every_stage(self):
        for kind in ('initialize', 'answered', 'revised', 'desktop'):
            event = dict(event=kind, answers=[] if kind == 'initialize' else [{'question':'风格','answer':'我要蓝色'}])
            with self.subTest(kind=kind), patch.object(flow, 'current', return_value=True), \
                 patch.object(flow.engine, 'generate', return_value={'text':'tsx'}) as model, \
                 patch.object(flow.sp, 'run', return_value=SimpleNamespace(returncode=0)), patch.object(flow,'log'):
                self.assertEqual(flow.compose(event,1), 'tsx')
                model.assert_called_once()
                sent, prompt = model.call_args.args
                self.assertEqual(sent, event)
                self.assertEqual(prompt.count("## Common"), 1)
                self.assertIn("## Home" if kind=="desktop" else "## Onboarding",prompt)
                self.assertNotIn("Feed / Panel",prompt)
                self.assertIn("LiveKit",prompt)
                self.assertIn('风格、布局、配色优先', prompt)
                self.assertNotIn('我要蓝色', prompt)
                if kind == 'desktop':
                    for api in ('apps', 'openApp', 'openAllApps', 'Shortcut', 'Wallpaper'):
                        self.assertIn('props.' + api, prompt)
                    self.assertNotIn('permission calls or extra imports', prompt)
                else:
                    self.assertIn('OnboardProps', prompt)
                    self.assertIn('系统权限', prompt)
                    self.assertNotIn('不要读取设备', prompt)
                    self.assertNotIn('props.openApp', prompt)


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

    def test_one_generation_and_no_rewriting_when_rejected(self):
        bad = SimpleNamespace(returncode=1,stderr='TSxxxx')
        for event in (flow.event_for({}), dict(event='desktop', answers=[])):
            with self.subTest(event=event), patch.object(flow,'current',return_value=True), \
                 patch.object(flow.engine,'generate',return_value={'text':'invalid'}) as model, \
                 patch.object(flow.sp,'run',return_value=bad) as check, patch.object(flow,'log'):
                with self.assertRaisesRegex(RuntimeError,'ONBOARD_COMPOSE_FAILED'):
                    flow.compose(event,0)
                model.assert_called_once_with(event, flow.screen_prompt(event))
                check.assert_called_once()
                self.assertIn('--review', check.call_args.args[0])

    def test_revisit_during_publish_does_not_generate_again(self):
        snap = {'active': True, 'revision': 2, 'state': {}}
        next_snap = dict(snap, revision=3)
        with patch.object(flow,'delivered', return_value=-1), \
             patch.object(flow, 'snapshot', side_effect=[snap,snap,next_snap,dict(snap,active=False)]), \
             patch.object(flow, 'visible', return_value=True), patch.object(flow,'current',return_value=True), \
             patch.object(flow, 'compose', side_effect=['first', 'next']) as compose, \
             patch.object(flow,'publish',side_effect=[False,True,True]) as publish, patch.object(flow,'log'):
            flow._serve()
        self.assertEqual(compose.call_count, 2)
        self.assertEqual([c.args[1] for c in publish.call_args_list], ['first','first','next'])

    def test_review_only_on_rejection_and_only_once(self):
        event = flow.event_for({})
        for success in [True, False]:
            with patch.object(flow,'current',return_value=True), patch.object(flow,'log'), \
                 patch.object(flow.engine,'generate',side_effect=[{'text':'bad source'},{'text':'fixed'}]) as model, \
                 patch.object(flow.sp,'run',side_effect=[SimpleNamespace(returncode=1,stderr="TS2305 secret"),
                    SimpleNamespace(returncode=0 if success else 1,stderr='TS2339')]):
                if success:
                    self.assertEqual(flow.compose(event,0,allow_review=True),'fixed')
                else:
                    with self.assertRaisesRegex(RuntimeError,'ONBOARD_COMPOSE_FAILED'):
                        flow.compose(event,0,allow_review=True)
                self.assertEqual(model.call_count,2)
                self.assertEqual(model.call_args.args[0],event)
                self.assertIn('Rings',model.call_args.args[1])
                self.assertNotIn('secret',model.call_args.args[1])
                self.assertNotIn('bad source',model.call_args.args[1])

    def test_no_review_after_new_answer(self):
        with patch.object(flow,'current',side_effect=[True,True,False]), patch.object(flow,'log'), \
             patch.object(flow.engine,'generate',return_value={'text':'bad'}) as model, \
             patch.object(flow.sp,'run',return_value=SimpleNamespace(returncode=1,stderr='TS2305')):
            with self.assertRaisesRegex(RuntimeError,'ONBOARD_COMPOSE_FAILED'):
                flow.compose(flow.event_for({}),0,allow_review=True)
            model.assert_called_once()

    def test_one_request_on_error(self):
        with patch.object(flow,'current',return_value=True), \
             patch.object(flow.engine,'generate',side_effect=RuntimeError('AGY_TIMEOUT')) as model, \
             patch.object(flow.sp,'run') as check, patch.object(flow,'log'):
            with self.assertRaisesRegex(RuntimeError,'AGY_TIMEOUT'):
                flow.compose(flow.event_for({}),0)
            model.assert_called_once()
            check.assert_not_called()



    def test_local_editor_staging_avoids_the_full_regeneration_retry_path(self):
        event=flow.event_for({'answers':[{'question':'Question','answer':'Answer'}],'desktopRequested':True})
        event['unused']='do not send'
        with patch.object(flow,'sp') as commands, patch.object(flow.engine,'generate') as agy, patch.object(flow,'log'):
            from unittest.mock import Mock
            runtime=Mock()
            runtime.run.return_value=SimpleNamespace(stop='accepted',source='checked',rounds=[{}])
            editor=flow.ScreenEditor(runtime,object(),object())
            self.assertEqual(flow.compose(event,7,allow_review=True,editor=editor),'checked')
            runtime.run.assert_called_once()
            req=runtime.run.call_args.args[0]
            self.assertNotIn('unused',req)
            self.assertFalse(req['capabilities']['publicImageSearch'])
            self.assertEqual(req['answers'],event['answers'])
            self.assertTrue(event['capabilities']['publicImageSearch'])
            agy.assert_not_called()
            commands.run.assert_not_called()

    def test_editor_declines_to_publish_when_exhausted_or_superseded(self):
        from unittest.mock import Mock
        editor=Mock()
        editor.run.return_value=SimpleNamespace(stop='limit',source=None,rounds=[])
        with patch.object(flow,'log'),patch.object(flow.engine,'generate') as agy:
            with self.assertRaisesRegex(RuntimeError,'ONBOARD_COMPOSE_FAILED'):
                flow.compose(flow.event_for({}),0,editor=editor)
            editor.run.return_value=SimpleNamespace(stop='superseded',source=None,rounds=[])
            self.assertIsNone(flow.compose(flow.event_for({}),0,editor=editor))
            agy.assert_not_called()

    def test_default_provider_and_fail_closed_configuration(self):
        with flow.edit_session('agy') as editor:
            self.assertIsNone(editor)
        with self.assertRaises(ValueError):
            with flow.edit_session('gpt-oss-120b'):
                self.fail('missing input')

if __name__=='__main__':
    unittest.main()
