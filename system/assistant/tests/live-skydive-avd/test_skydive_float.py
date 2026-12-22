"""Offline tests for placement, two-phase MDX and the non-navigation wire contract."""
from collections import defaultdict
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import struct
import sys
from threading import Event
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, call, patch

# Import the actual validators without importing the provider or needing a QA checkout's PYTHONPATH.
HERE = Path(__file__).resolve().parent
PATHS = [HERE, HERE.parent / 'live-onboard-avd', HERE.parent / 'live-voice-edit']
with patch.object(sys, 'path', [*map(str, PATHS), *sys.path]), patch.dict(sys.modules, cerebras_patch=Mock()):
    import bridge
    import skydive_float as flow
    with patch.dict(sys.modules,frametime=Mock(),liveui=Mock()):
        from aa_demo import bill_tools


TRIGGER = dict(label='看明细', x=.78, y=.45, bg='#123F39', fg='#fffFff', shape='pill')
REQUEST = '列出当前可见的条目'
CONTEXT = {'rows': [{'title': '测试行', 'amount': 8}]}
DECISION = json.dumps(dict(TRIGGER, request=REQUEST), ensure_ascii=False)
FIRST = 'export function usePage() { return {count: 1} }\n\n<View><Text>{ui.count}</Text></View>'
SECOND = '<View><Text>更多</Text></View>'
FULL = FIRST + '\n\n' + SECOND
REGISTER = b'\n;globalThis.__liveFloatRegister(function(React,require,exports){'
APPLY = b'\n;globalThis.__liveFloatApply(function(React,require,exports){'
BODY = b'exports.text="__liveFloatRegister";});'
BUNDLE = b'/* runtime */' + REGISTER + BODY
SPLIT = APPLY + BODY
BUTTON = dict(label=TRIGGER['label'], x=7, y=12, w=101, h=48)
OPEN = dict(x=48, y=40, ms=1234, ns=45678)


class ContentPlacementTests(unittest.TestCase):
    def test_driver_uses_intent_not_y_or_argument_order(self):
        buttons = [dict(label='勾选', x=320, y=800), dict(label='折扣', x=770, y=550),
                   dict(label='平摊', x=600, y=905)]
        requests = [('打车报销', {}), ('折扣计算器', {}), ('早餐分摊', {})]
        before = [b.copy() for b in buttons]
        self.assertEqual(bill_tools(buttons, requests), [2, 0, 1])
        self.assertEqual(before, buttons)

    def test_group_chat_matches_overlapping_references_and_unordered_buttons(self):
        buttons=[dict(label='结清'),dict(label='乘车'),dict(label='试算')]
        intents=[('整单清账，包括晚饭、打车和奶茶',{}),('打车选乘客',{}),('晚饭试算',{})]
        self.assertEqual(bill_tools(buttons,intents,True),[2,1,0])

    def test_ambiguous_tools_do_not_fall_back_to_position(self):
        buttons = [dict(label='工具', y=y) for y in (40, 80, 120)]
        with self.assertRaisesRegex(RuntimeError, 'AMBIGUOUS_TOOL'):
            bill_tools(buttons, [('通用计算器', {})] * 3)


class Placement(unittest.TestCase):
    def test_request_is_separate_from_window_options(self):
        self.assertEqual(flow.decision(DECISION), (REQUEST, TRIGGER))
        edge = dict(TRIGGER, x=0, y=1, shape='rounded')
        self.assertEqual(flow.decision(json.dumps(dict(edge, request=REQUEST))), (REQUEST, edge))

    def test_rejects_out_of_range_nonfinite_or_wrong_type(self):
        for axis in ('x', 'y'):
            for value in (-.01, 1.01, float('nan'), float('inf'), True, False, '0.3', None):
                with self.subTest(axis=axis, value=value), self.assertRaisesRegex(RuntimeError, 'TRIGGER_POINT'):
                    flow.decision(json.dumps({**TRIGGER, 'request': REQUEST, axis: value}))

    def test_rejects_malformed_or_ambiguous_output(self):
        for raw in ('', 'not JSON', DECISION + '{}', '{"x":0,' + DECISION[1:]):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                flow.decision(raw)
        for raw in ('null', '[]', json.dumps(TRIGGER), DECISION[:-1] + ',"tap":true}'):
            with self.subTest(raw=raw), self.assertRaisesRegex(RuntimeError, 'TRIGGER_SCHEMA'):
                flow.decision(raw)

    def test_rejects_unusable_trigger_and_cancelled_request(self):
        for key, value, code in (
            ('shape', 'square', 'TRIGGER_SHAPE'), ('bg', '#FFF', 'TRIGGER_COLOR'),
            ('fg', '#000000ff', 'TRIGGER_COLOR'), ('fg', 1234, 'TRIGGER_COLOR'),
            ('label', '一', 'TRIGGER_TITLE'), ('label', '换\n行', 'TRIGGER_TITLE'),
            ('label', '1234567', 'TRIGGER_TITLE'), ('request', ' ', 'EMPTY_INTENT'),
            ('request', '算了。', 'EMPTY_INTENT'), ('request', 'a' * 1001, 'EMPTY_INTENT'),
        ):
            with self.subTest(key=key, value=value), self.assertRaisesRegex(RuntimeError, code):
                flow.decision(json.dumps({**TRIGGER, 'request': REQUEST, key: value}))

    def test_increment_strips_only_the_runtime_and_rewrites_one_registration(self):
        self.assertEqual(flow.split_bundle(BUNDLE), SPLIT)
        for invalid in (b'', b'no marker', REGISTER + BODY, BUNDLE + REGISTER + BODY):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(RuntimeError, 'INVALID_INCREMENT'):
                flow.split_bundle(invalid)


class OfflineCase(unittest.TestCase):
    def replace(self, target, name, **kwargs):
        part = patch.object(target, name, **kwargs)
        self.addCleanup(part.stop)
        return part.start()

    def setUp(self):
        self.files = defaultdict(Mock)
        self.folder = MagicMock(spec=Path)
        self.folder.__truediv__.side_effect = self.files.__getitem__
        self.channel = object()
        self.report = {'calls': []}
        self.build = Mock(return_value=(BUNDLE, 'compiled', ''))
        self.respond = Mock(side_effect=[(FIRST, {}), (SECOND, {})])
        provider = SimpleNamespace(MODEL='gpt-oss-120b', complete=self.respond)
        self.replace(flow.ui_agent, 'provider', new=provider)
        self.replace(flow.f.sp, 'Popen', side_effect=AssertionError('no subprocess in offline tests'))

    def block(self, prior=''):
        return flow.write_block(REQUEST, CONTEXT, prior, self.build, None, self.channel, self.folder, self.report)


class Blocks(OfflineCase):
    def test_normalize_only_the_first_hook_and_preserve_raw_source(self):
        raw = FIRST[len('export '):]
        self.respond.side_effect = [(raw, {}), (SECOND, {})]
        self.assertEqual(self.block(), (BUNDLE, FIRST))
        self.assertEqual(self.block(FIRST), (SPLIT, FULL))
        self.assertEqual(self.build.call_args_list, [call(FIRST), call(FULL)])
        self.files['stream-0.mdx'].write_text.assert_called_once_with(raw)
        self.files['stream.mdx'].write_text.assert_called_once_with(FIRST)
        self.files['append.mdx'].write_text.assert_called_once_with(FULL)
        self.assertTrue(self.report['calls'][0]['normalized_export'])
        self.assertEqual(self.report['calls'][1]['source_hash'], sha256(FULL.encode()).hexdigest())
        args, options = self.respond.call_args
        self.assertIs(options['channel'], self.channel)
        self.assertIs(args[1]['stream'], True)
        messages = args[1]['messages']
        self.assertEqual(json.loads(messages[1]['content']), {'request': REQUEST, 'visible': CONTEXT})
        self.assertEqual(messages[2], dict(role='assistant', content=FIRST))

    def test_invalid_append_cannot_overwrite_first_or_bypass_budget(self):
        self.respond.side_effect = [(FIRST, {}), ('<View>{useState(0)}</View>', {})]
        with self.assertRaisesRegex(RuntimeError, 'REJECTED_APPEND'):
            self.block(FIRST)
        self.assertEqual(self.respond.call_count, 2)
        self.build.assert_not_called()
        self.assertNotIn('append.mdx', self.files)

    def test_failed_preflight_repairs_only_the_new_section(self):
        bad = '<View><Text>{ui.missing}</Text></View>'
        self.respond.side_effect = [(bad, {}), (SECOND, {})]
        self.build.side_effect = [(None, None, 'unknown field'), (BUNDLE, 'compiled', '')]
        self.assertEqual(self.block(FIRST), (SPLIT, FULL))
        self.assertEqual(self.build.call_args_list, [call(FIRST + '\n\n' + bad), call(FULL)])
        self.assertIn('unknown field', self.respond.call_args[0][1]['messages'][-1]['content'])

    def test_unsafe_source_never_reaches_build(self):
        self.respond.side_effect = [('data:image/png;base64,AA', {})]
        with self.assertRaisesRegex(RuntimeError, 'INVALID_WIDGET'):
            self.block()
        self.build.assert_not_called()
        self.assertFalse(self.files)


class Presentation(OfflineCase):
    def setUp(self):
        super().setUp()
        self.voice = Mock(done=True, ended=True, audible=True)
        self.voice.take.return_value = DECISION
        self.click = Mock()
        self.current = Mock(return_value=True)
        self.write = self.replace(flow.f, 'write')
        self.wait = self.replace(flow, 'wait_file', side_effect=[BUTTON, OPEN])
        self.frame = self.replace(flow.f, 'read', side_effect=[
            {'sha256': sha256(BUNDLE).hexdigest()}, {'sha256': sha256(SPLIT).hexdigest()}])
        self.tree = self.replace(flow.f, 'tree', return_value={'items': ['a', 'b']})
        self.capture = self.replace(flow.f, 'adc', return_value=b'capture')
        self.publish = self.replace(flow.f, 'publish', side_effect=lambda data, **kw: sha256(data).hexdigest())

    def present(self, on_part=None):
        flow.present(self.voice, CONTEXT, self.build, None, self.channel, self.folder, self.report,
                     current=self.current, click=self.click, on_part=on_part)

    def test_generation_after_click_overlaps_first_frame_and_interaction(self):
        started, opened, appending, interacted = (Event() for _ in range(4))
        def complete(key, payload, *, on_delta, **kwargs):
            if len(payload['messages']) == 2:
                self.assertTrue(opened.is_set())
                started.set()
                text = FIRST
            else:
                self.publish.assert_called_once_with(BUNDLE)
                appending.set()
                self.assertTrue(interacted.wait(3))
                text = SECOND
            on_delta(text)
            return text, {}

        def wait(name, *args):
            self.publish.assert_not_called()
            if name == 'button.json':
                self.assertFalse(started.is_set())
                return BUTTON
            self.assertEqual(name, 'open.json')
            self.click.assert_called_once_with(BUTTON)
            opened.set()
            return OPEN

        def on_part(frame, tree):
            self.assertTrue(appending.wait(3))
            self.assertEqual(frame['sha256'], sha256(BUNDLE).hexdigest())
            self.assertEqual(tree, self.tree.return_value)
            self.publish.assert_called_once_with(BUNDLE)
            interacted.set()

        self.respond.side_effect = complete
        self.wait.side_effect = wait
        self.present(on_part=on_part)
        self.assertEqual(self.write.call_args_list[0], call('mic', 'off'))
        name, body = self.write.call_args_list[1].args
        self.assertEqual((name, json.loads(body)), ('trigger', TRIGGER))
        self.assertEqual(self.publish.call_args_list, [call(BUNDLE), call(SPLIT, split=True)])
        self.assertEqual(self.report['open'], OPEN)
        self.assertEqual(self.report['part_frame']['sha256'], self.report['part_sha'])
        self.assertEqual(self.report['bundle_sha'], sha256(SPLIT).hexdigest())
        self.assertEqual([(t['phase'], t['chunks']) for t in self.report['calls']], [('stream', 1), ('append', 1)])
        self.files['part.png'].write_bytes.assert_called_once_with(b'capture')

    def test_incomplete_voice_or_stale_start_has_no_side_effects(self):
        self.voice.audible = False
        with self.assertRaisesRegex(RuntimeError, 'VOICE_INCOMPLETE'):
            self.present()
        self.voice.audible = True
        self.current.return_value = False
        with self.assertRaisesRegex(RuntimeError, 'STALE_SCREEN'):
            self.present()
        self.respond.assert_not_called()
        self.write.assert_not_called()
        self.publish.assert_not_called()

    def test_wrong_button_is_never_clicked(self):
        self.wait.side_effect = [dict(BUTTON, label='别的按钮')]
        with self.assertRaisesRegex(RuntimeError, 'CHANGED_TITLE'):
            self.present()
        self.click.assert_not_called()
        self.publish.assert_not_called()

    def test_no_button_press_means_zero_generation(self):
        finished = Event()

        def complete(*args, **kwargs):
            finished.set()
            return BUNDLE, FIRST

        def wait(name, *args):
            if name == 'button.json':
                return BUTTON
            self.assertFalse(finished.is_set())
            self.publish.assert_not_called()
            raise RuntimeError('FLOAT_NO_OPEN')

        self.replace(flow, 'write_block', side_effect=complete)
        self.wait.side_effect = wait
        self.click = None
        with self.assertRaisesRegex(RuntimeError, 'FLOAT_NO_OPEN'):
            self.present()
        self.publish.assert_not_called()

    def test_cancelled_before_append_does_not_replace_the_first_block(self):
        self.voice.require_live.side_effect = [None, None, None, RuntimeError('SESSION_CLOSED')]
        with self.assertRaisesRegex(RuntimeError, 'SESSION_CLOSED'):
            self.present()
        self.publish.assert_called_once_with(BUNDLE)

    def test_stale_before_first_publication(self):
        self.current.side_effect = [True, False]
        with self.assertRaisesRegex(RuntimeError, 'STALE_SCREEN'):
            self.present()
        self.publish.assert_not_called()

    def test_screen_changed_during_append(self):
        self.current.side_effect = [True, True, True, False]
        with self.assertRaisesRegex(RuntimeError, 'STALE_DOCUMENT'):
            self.present()
        self.publish.assert_called_once_with(BUNDLE)

    def test_replaced_prior_document_cannot_publish_increment(self):
        self.replace(flow, 'write_block', side_effect=[(BUNDLE, FIRST), (SPLIT, SECOND)])
        with self.assertRaisesRegex(RuntimeError, 'STALE_DOCUMENT'):
            self.present()
        self.publish.assert_called_once_with(BUNDLE)

    def test_mismatched_final_receipt_is_not_success(self):
        self.frame.side_effect = [{'sha256': sha256(BUNDLE).hexdigest()}] * 2
        with self.assertRaisesRegex(RuntimeError, 'SPLIT_NOT_ACTIVE'):
            self.present()


class Delivery(unittest.TestCase):
    def test_bundle_then_atomic_marker_and_matching_visible_receipt(self):
        for data, split, filename, marker in ((BUNDLE, False, 'index.android.bundle', 'ready'),
                                               (SPLIT, True, 'split.js', 'split-ready')):
            digest = sha256(data).hexdigest()
            with self.subTest(split=split), patch.object(flow.f, 'focus'), patch.object(flow.f, 'sleep'), \
                    patch.object(flow.f, 'write') as write, \
                    patch.object(flow.f, 'read', side_effect=['previous', digest]) as read:
                self.assertEqual(flow.f.publish(data, split=split), digest)
                self.assertEqual(write.call_args_list, [call(filename, data), call(marker, digest)])
                self.assertEqual(read.call_args_list, [call('visible', raw=True)] * 2)


class OverlayWire(unittest.TestCase):
    def setUp(self):
        self.live = Mock()
        modules = patch.dict(sys.modules, liveui=self.live)
        modules.start()
        self.addCleanup(modules.stop)
        patcher = patch.object(bridge.socket, 'create_connection')
        self.connect = patcher.start()
        self.addCleanup(patcher.stop)
        self.socket = self.connect.return_value.__enter__.return_value
        self.sky = bridge.Bridge(1)
        self.sky.single = Mock()
        self.verify = Mock(return_value=True)

    def wire(self):
        events = ('CONNECTING CONNECTED SESSION_CREATED READY PCM_RECEIVED SPEECH_START RTC_AUDIO '
                  'SPEECH_END AUDIO_END RTC_AUDIO_END PANEL_RECEIVED PANEL DONE').split()
        lines = [json.dumps({'type': name}).encode() + b'\n' for name in events]
        self.socket.makefile.return_value = BytesIO(b''.join(lines))
        self.socket.sendall.reset_mock()

    def test_custom_target_checked_twice_without_navigation_and_overlay_opt_in(self):
        for enabled in (True, False):
            with self.subTest(overlay=enabled):
                self.wire()
                self.verify.reset_mock()
                self.sky.run(b'12', target_check=self.verify, overlay=enabled)(b'img', Mock())
                self.assertEqual(self.verify.call_count, 2)
                self.live._target.assert_not_called()
                header, pcm = [c.args[0] for c in self.socket.sendall.call_args_list]
                expected = dict(op='prepare', png=3, pcm=0)
                if enabled:
                    expected['overlay'] = True
                fields = json.loads(header[4:-3])
                self.assertEqual(fields, expected)
                if enabled:
                    self.assertIs(fields['overlay'], True)
                self.assertEqual(pcm, struct.pack('>I', 2) + b'12')

    def test_overlay_rejects_missing_verifier_invalid_verifier_and_navigation(self):
        for options in ({}, {'target_check': True},
                        dict(target_check=self.verify, navigate=Mock(), followup=b'34')):
            with self.subTest(options=options), self.assertRaises(ValueError):
                self.sky.run(b'12', overlay=True, **options)
        self.connect.assert_not_called()

    def test_overlay_requires_a_boolean_even_for_falsy_values(self):
        for value in (0, 1, None, 'false', 'true', [], {}):
            with self.subTest(overlay=value), self.assertRaises(ValueError):
                self.sky.run(b'12', target_check=self.verify, overlay=value)
        self.connect.assert_not_called()

    def test_target_change_stops_before_any_audio(self):
        self.verify.side_effect = [False, True, False]
        with self.assertRaisesRegex(RuntimeError, 'Wrong .*target'):
            self.sky.run(b'12', target_check=self.verify, overlay=True)(b'img', Mock())
        self.connect.assert_not_called()
        self.wire()
        with self.assertRaisesRegex(RuntimeError, 'Wrong .*target'):
            self.sky.run(b'12', target_check=self.verify, overlay=True)(b'img', Mock())
        self.socket.sendall.assert_called_once()
        self.sky.single.assert_called_once_with('stop')
        self.assertIsNone(self.sky._active)
