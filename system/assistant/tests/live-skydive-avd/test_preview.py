import json
from pathlib import Path
from contextlib import closing
import unittest
import types
from unittest.mock import patch
import measure
import preview


class Preview(unittest.TestCase):
    def test_reject_bad_data(self):
        for item in ({'onPress': 'abc'}, {'color': 'red'}, {'size': 400},
                     {'text': 'a\nb'}, {'text': 'x' * 181}, {'size': True}):
            self.assertIsNone(preview.display({'1': item}, '', None))
        self.assertIsNone(preview.display({'constructor': {'size': 12}}, '', None))

    def test_tint_honors_explicit_hex(self):
        change = {'1': {'color': '#010101'}}
        self.assertEqual(preview.display(change, '使用 #010101', '#171719'), change)
        self.assertNotEqual(preview.display(change, '改亮一些', '#171719'), change)

    def test_stream_rollback_and_duplicate(self):
        source = """import {Label} from '../livekit';
import type {DesktopProps} from './desktopContract';
export default function Desktop(props: DesktopProps) { return <Label>Initial</Label>; }"""
        with closing(preview.Preview(source)) as r:
            self.assertTrue(r.count)
            model = types.SimpleNamespace(on_source=None)
            record = {}
            # Use real TSX parser with only the transport replaced.
            from contextlib import nullcontext
            transport = object()
            acks = []
            write, read = preview._write, preview._read
            with patch.object(preview, 'pipe', return_value=nullcontext(transport)), \
                    patch.object(preview, '_write', side_effect=lambda p,m: acks.append(m) if p is transport else write(p,m)), \
                    patch.object(preview, '_read', side_effect=lambda p: b'applied' if p is transport else read(p)):
                with self.assertRaisesRegex(RuntimeError, 'discard'):
                    with r.sending(None, model, record, lambda: True, lambda: 'Test', None):
                        model.on_source(source.replace('Initial', 'Title'))
                        model.on_source(source.replace('Initial', 'Title'))
                        model.on_source(source.replace('Initial', 'Title').replace('return', 'fail(); return'))
                        model.on_source(source)
                        raise RuntimeError('discard')
            self.assertIsNone(model.on_source)
            self.assertEqual(acks, [{'0': {'text': 'Title'}}, {}])
            self.assertEqual([r['state'] for r in record['stream']], ['cache_ack','unchanged','defer','reset'])

    def test_visible_before_signed_cut(self):
        sync = {'offset_ns':0, 'error_ns':0}
        r = dict(path='skydive-webrtc', events=[
            dict(type='SPEECH_END', ms=0), dict(type='PANEL', ms=100)],
            host=dict(publish_ns=300000000), committed=True,
            stream=[dict(sent_ns=190000000)],
            frames=dict(visible_ns=200000000, hot_frame_ns=450000000,visible_method="android_overlay"))
        times = measure._timings(r, sync, sync)
        self.assertEqual(times['speech_end_to_preview'], 200)
        self.assertIsNone(times['publish_to_visible'])
        self.assertEqual(times['visible_before_publish'], 100)
        self.assertEqual(times['speech_end_to_hot'], 450)
        r["stream"] = [{"state":"defer"}]
        self.assertIsNone(measure._timings(r,sync,sync)["speech_end_to_preview"])

