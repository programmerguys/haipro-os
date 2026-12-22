"""No adb or model process. Simulate version races at the handoff to the real Home."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import desktop
import flow


class Handoff(unittest.TestCase):
    def setUp(self):
        self.answers = [{'question':'one','answer':'alpha'}, {'question':'two','answer':'beta'}]
        self.request = {'answers':self.answers, 'desktopRequested':True, 'ignored':'discard this'}
        self.snap = {'revision':7,'active':True,'state':self.request}

    def test_no_persona_for_blank_or_skipped_setup(self):
        self.assertEqual(flow.event_for({'desktopRequested':True})['event'],'initialize')
        self.assertEqual(flow.event_for({'answers':self.answers})['event'],'answered')
        event=flow.event_for(self.request)
        self.assertEqual(event['event'],'desktop')
        self.assertEqual(event['answers'],self.answers)
        self.assertNotIn('discard this',json.dumps(event))

    def test_generated_module_is_the_model_output(self):
        with TemporaryDirectory() as tmp:
            src=Path(tmp)/'liveonboard'
            app=Path(tmp)/'livehome'
            src.mkdir()
            app.mkdir()
            desktop.stage(src,7,'model output')
            self.assertEqual((src.parent/'livekit/index.ts').read_bytes(),(desktop.APP/'livekit/index.ts').read_bytes())
            self.assertFalse(list((src.parent/'livekit').glob('*.test.*')))
            self.assertEqual((app/'GeneratedDesktop.tsx').read_text(),'model output')
            self.assertIn('revision: 7',(app/'desktopProgram.ts').read_text())
            desktop.stage(src,8)
            self.assertFalse((app/'GeneratedDesktop.tsx').exists())
            self.assertIn('= null',(app/'desktopProgram.ts').read_text())

    def test_no_activation_on_uncommitted_or_stale_cut(self):
        for status,outcome,stale in [('TRIAL','cut',False),('COMMITTED','held',False),('COMMITTED','cut',True)]:
            result=SimpleNamespace(returncode=0,stdout=json.dumps(dict(status=status,outcome=outcome,
                pidBefore='5',pidAfter='5',firstFrameMs=120,buildId='qa')))
            with patch.object(flow,'current',side_effect=[True,False] if stale else [True,True]), \
                 patch.object(flow,'visible',return_value=True), patch.object(flow,'log'), \
                 patch.object(flow.sp,'run',return_value=result),patch.object(flow.time,'sleep'), \
                 patch.object(desktop,'stage'), patch.object(desktop,'activate') as activate:
                if stale:
                    self.assertFalse(flow.publish(7,'tsx',personal=True))
                else:
                    with self.assertRaisesRegex(RuntimeError,'PUSH_FAILED'):
                        flow.publish(7,'tsx',personal=True)
                activate.assert_not_called()

    def test_handoff_requires_current_confirmed_request(self):
        for snap in [dict(self.snap,active=False),dict(self.snap,revision=8),dict(self.snap,state={})]:
            with patch.object(desktop,'call',return_value=snap),patch.object(desktop,'_arm') as arm:
                with self.assertRaisesRegex(RuntimeError,'STALE'):
                    desktop.activate(None,7)
                arm.assert_not_called()

    def test_failed_handoff_reverts_only_owned_changes(self):
        before={'revision':10,'mode':'single'}
        changed={'revision':11,'mode':'classic'}
        with patch.object(desktop,'call',side_effect=[self.snap,before,self.snap,RuntimeError('decline'),self.snap]), \
             patch.object(desktop,'_arm',return_value=[desktop.MASTER]), \
             patch.object(desktop,'_files') as files,patch.object(desktop,'_mode',return_value=changed) as switch:
            with self.assertRaisesRegex(RuntimeError,'decline'):
                desktop.activate(None,7)
            files.assert_called_once_with(None,'rm -f live_home_surface')
            switch.assert_called_with(None,'single',changed)


if __name__ == '__main__':
    unittest.main()
