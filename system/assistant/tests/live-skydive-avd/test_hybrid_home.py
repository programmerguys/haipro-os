"""Offline invariants for the two-AVD voice experiment."""
import json
from pathlib import Path
import sys
from unittest import TestCase
from unittest.mock import Mock,patch
from tempfile import TemporaryDirectory
from types import SimpleNamespace

for module in ('live-voice-edit','live-onboard-avd'):
    sys.path.insert(0,str(Path(__file__).resolve().parent.parent/module))
import hybrid_home as h


class ReplayTests(TestCase):
    def setUp(self):
        base=TemporaryDirectory()
        self.addCleanup(base.cleanup)
        self.base=Path(base.name)
        self.prior=self.base/'run'
        stage=self.prior/'06'
        stage.mkdir(parents=True)
        self.dest=self.base/'fresh'
        self.dest.mkdir()
        (stage/'ready.mdx').write_text('document')
        (stage/'ready.tsx').write_text('checked')
        (stage/'receipt.json').write_text(json.dumps(dict(status='COMMITTED',buildId='original')))
        self.item=dict(ok=True,case='desk',version=1,published_by='agy',
                       mdx_sha=h.dispatch.digest('document'),
                       stage=dict(dir='06',build='original',sha256=h.dispatch.digest('checked')))
        self.report=dict(restored=True,trials=[self.item])
        self.session=h.dispatch.DesktopSession(None,None,None)
        self.run=Mock(report={},source='initial')
        self.run.stage.return_value=(self.dest,{})

    def restore(self,publish):
        (self.prior/'summary.json').write_text(json.dumps(self.report))
        with patch.object(h.Path,'cwd',return_value=self.base), \
             patch.object(h.dispatch,'validate',return_value=('checked','')), \
             patch.object(h.j.live,'publish',publish),patch.object(h,'sleep'):
            h.restore_first(self.run,self.prior,'desk',self.session)

    def test_replay_original_and_version(self):
        publish=Mock(return_value={'status':'COMMITTED'})
        self.restore(publish)
        self.assertEqual(self.session.head,h.dispatch.Revision(1,'document','checked'))
        self.assertEqual(self.run.source,'checked')
        self.assertEqual(publish.call_count,1)

    def test_modified_source_rejected(self):
        (self.prior/'06'/'ready.mdx').write_text('substitute')
        publish=Mock()
        with self.assertRaisesRegex(ValueError,'BASE_DIGEST'):
            self.restore(publish)
        publish.assert_not_called()

    def test_unrestored_and_mismatched_build(self):
        self.report['restored']=False
        with self.assertRaisesRegex(ValueError,'BASE_NOT_RESTORED'):
            self.restore(Mock())
        self.report['restored']=True
        self.item['stage']['build']='another'
        with self.assertRaisesRegex(ValueError,'BASE_RECEIPT'):
            self.restore(Mock())

    def test_speech_end_to_first_frame_clock(self):
        unit=1_000_000
        capture=SimpleNamespace(sync1=dict(offset_ns=9*unit),sync2=dict(offset_ns=11*unit))
        event=dict(events=[dict(type='SPEECH_END',ns=100*unit,ms=500),
                           dict(type='PANEL',ns=250*unit,ms=650)],
                   dispatched_ns=675*unit,calls=[dict(start_ns=675*unit,end_ns=890*unit),
                                              dict(start_ns=900*unit,end_ns=1200*unit,check_ns=1300*unit)],
                   stage=dict(dispatch_ns=1305*unit,confirmed_ns=2110*unit))
        self.assertEqual(h.timing(event,capture),490*unit)
        self.assertEqual((event['sky_ms'],event['dispatch_ms'],event['model_ms'],event['check_ms']),
                         (150,185,515,100))
