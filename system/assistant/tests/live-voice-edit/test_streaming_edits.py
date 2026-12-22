"""Offline tests for provisional source snapshots during a real SSE decoding path."""
import json
import tempfile
import time
import unittest
from unittest.mock import Mock, patch

import ui_agent as ui


BASE = "const title = '练习';\nconst color = 'white';\nexport default () => <Text>{title}</Text>;\n"
BLUE = BASE.replace("white", "blue")
TITLE = BASE.replace("练习", "排练")


def reply(*pairs, escape=False):
    return json.dumps({'edits': [dict(find=a, replace=b) for a, b in pairs]}, ensure_ascii=escape)


def frames(parts, finish='stop'):
    def frame(**fields):
        return b'data: ' + json.dumps({'choices': [fields]}, ensure_ascii=False).encode() + b'\n'
    yield frame(delta={'reasoning': reply(('white', 'hidden'))})
    for part in parts:
        yield frame(delta={'content': part})
    if finish:
        yield frame(delta={}, finish_reason=finish)
    yield b'data: [DONE]'


class PrefixTests(unittest.TestCase):
    def setUp(self):
        https = patch.object(ui.provider.http.client, 'HTTPSConnection')
        self.http = https.start()
        self.addCleanup(https.stop)
        self.response = self.http.return_value.getresponse.return_value
        self.response.status = 200
        self.response.__iter__.side_effect = lambda: next(self.replies)
        self.seen = []
        self.model = ui.GPTOSS('offline', on_source=self.seen.append)
        self.checker = Mock(return_value={'ok': True, 'issue': ''})
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = tmp.name

    def edit(self, *replies, current=lambda: True, **kwargs):
        self.replies = iter(replies)
        return ui.run({'event': 'desktop'}, 'sample', self.model, self.checker, self.path,
                      existing=BASE, request='Update L1', current=current, **kwargs)

    def test_visible_content_emits_before_next_frame_without_publishing(self):
        def parts():
            yield ' \n{ "edits" : [ {"replace":"blue",'
            yield '"find":"white"'
            self.assertEqual(self.seen, [])
            yield '}'
            self.assertEqual(self.seen, [BLUE])
            self.checker.assert_not_called()
            yield ' , {"find":"练习", "replace":"排练"}'
            self.assertEqual(self.seen, [BLUE, TITLE.replace('white', 'blue')])
            self.checker.assert_not_called()
            yield ' ] }'
        result = self.edit(frames(parts()))
        self.assertEqual(result.source, self.seen[-1])
        self.assertEqual(result.stop, 'accepted')
        self.checker.assert_called_once()
        self.assertEqual(len(result.rounds), 1)

    def test_chinese_unicode_escapes_quotes_and_jsx_braces_split_anywhere(self):
        text = '标记 "}, {\\"find\\" "\n颜色 🎶'
        for escaped in (True, False):
            payload = reply(('练习', text), ('{title}', '{title + "}"}'), escape=escaped)
            expected = ui.apply_edits(BASE, payload)[0]
            self.seen.clear()
            self.edit(frames(list(payload)))
            self.assertEqual(self.seen, [BASE.replace('练习', text), expected])

    def test_same_chunk_uses_original_anchors_and_skips_no_ops(self):
        data = reply(('练习', 'white'), ('white', '练习'), ('<Text>', '<Text>'))
        result = self.edit(frames([data]))
        self.assertEqual(self.seen, [BASE.replace('练习', 'white'), ui.apply_edits(BASE, data)[0]])
        self.assertEqual(result.source, self.seen[-1])

    def test_disambiguation_uses_unannotated_source(self):
        result = self.edit(frames([reply(('const', 'let'))]),
                           frames([reply(('@L2-2', "const color = 'blue';"))]))
        self.assertEqual(self.seen, [BLUE])
        self.assertEqual(result.source, BLUE)
        self.checker.assert_called_once()

    def test_diagnostic_anchors_cannot_come_from_user_text(self):
        self.checker.side_effect = [{'ok': False, 'issue': 'TS2322 L2:1 bad prop'},
                                    {'ok': True, 'issue': ''}]
        result = self.edit(frames([reply(('练习', '排练'))]),
                           frames([reply(('@D1', "const color = 'blue';"))]))
        self.assertEqual(self.seen, [TITLE, TITLE.replace('white', 'blue')])
        self.assertEqual(result.source, self.seen[-1])

    def test_ambiguous_duplicate_overlapping_and_malformed_edits_do_not_leak(self):
        for data, expected in [
            (reply(('white', 'blue'), ('white', 'green')), [BLUE]),
            (reply(('white', 'blue'), ('whit', 'gre')), [BLUE]),
            (reply(('white', 'white'), ('white', 'blue')), []),
            (reply(('const', 'let'), ('white', 'blue')), []),
            (reply(('@D1', 'line')), []),
            (reply(('white', 'blue'))[:-3], []),
            (reply(('white', 'data:image/png')), []),
            ('{"edits":[{"find":"color","find":"white","replace":"x"}]}', []),
            ('{"edits":[{"find":"white","replace":123}]}', []),
            ('{"edits":[{"find":"white","replace":"ok","other":"x"}]}', []),
            ('{"edits":[{"find":"white","replace":"\\ud800"}]}', []),
            ('{"extra":true,"edits":[{"find":"white","replace":"x"}]}', []),
        ]:
            with self.subTest(data=data):
                self.seen.clear()
                self.replies = iter([frames([data])])
                self.assertEqual(self.model.edit({}, 'prompt', BASE, '', time.monotonic()+5), data)
                self.assertEqual(self.seen, expected)

    def test_no_speculation_for_invalid_indexed_ranges(self):
        for rng in ('@L3-1', '@L1-500', '@L0-0', '@D1', 'white'):
            self.replies = iter([frames([reply((rng, 'x'))])])
            self.model.edit({}, 'prompt', BASE, ui.INDEXED, time.monotonic()+5)
        self.assertEqual(self.seen, [])

    def test_unused_handles_cannot_match_a_label(self):
        for handle in ('@D9', '@L2-2'):
            self.replies = iter([frames([reply((handle, 'x'))])])
            self.model.edit({}, 'prompt', BASE.replace('white', handle), '', time.monotonic()+5)
        self.assertEqual(self.seen, [])

    def test_stream_budget_is_shared_across_edits_in_one_delta(self):
        with patch.object(ui, 'time') as clock, patch.object(ui.provider, 'time', clock):
            clock.monotonic.return_value = 500.0

            def preview(candidate):
                self.seen.append(candidate)
                clock.monotonic.return_value += 2

            self.model.on_source = preview
            result = self.edit(frames([reply(('white', 'blue'), ('练习', '排练'))]), seconds=1)
        self.assertEqual(result.stop, 'deadline')
        self.assertEqual(self.seen, [BLUE])
        self.assertIsNone(result.source)
        self.checker.assert_not_called()

    def test_interruption_keeps_complete_prefix_provisional(self):
        result = self.edit(frames([reply(('white', 'blue'))], finish='length'))
        self.assertEqual(self.seen, [BLUE])
        self.assertIsNone(result.source)
        self.assertEqual(result.stop, 'unavailable')
        self.checker.assert_not_called()
        self.assertEqual(self.http.call_count, 1)
        self.http.return_value.close.assert_called_once()

    def test_superseded_between_objects_in_one_delta(self):
        result = self.edit(frames([reply(('white', 'blue'), ('练习', '排练'))]),
                           current=lambda: not self.seen)
        self.assertEqual(self.seen, [BLUE])
        self.assertEqual(result.stop, 'superseded')
        self.assertIsNone(result.source)
        self.checker.assert_not_called()

    def test_no_callback_remains_final_only(self):
        self.model.on_source = None
        result = self.edit(frames([reply(('white', 'blue'))]))
        self.assertEqual(result.source, BLUE)
        self.assertEqual(self.seen, [])
        self.checker.assert_called_once()


if __name__ == '__main__':
    unittest.main()
