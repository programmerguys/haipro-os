"""Offline checks for the short lesson. No device, compiler process or model."""
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from time import monotonic, monotonic_ns
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

HERE = Path(__file__).resolve().parent
PATHS = [HERE, HERE.parent / 'live-voice-edit', HERE.parent / 'live-onboard-avd']
with patch.object(sys, 'path', [*map(str, PATHS), *sys.path]), patch.dict(sys.modules, liveui=Mock()):
    import live_followups as lesson
    from test_generative_turns import Host


def scrub(value):
    return dict(type='slider', label='回补价', value={'text': str(value)})


def button(label, x, y, disabled=False):
    return dict(type='button', label=label, x=x, y=y, w=60, h=36, disabled=disabled)


def document(quote, graphic=''):
    return ('export function usePage(){const [p,setP]=useState(' + str(quote) + ');return {p,setP}}\n\n'
            '<View>' + graphic + '<Text>盈亏 {(100-ui.p)*10} 元</Text>'
            '<Scrub label="回补价" min={90} max={110} step={1} value={ui.p} onChange={ui.setP}/>'
            '<Next label="Pick" intent="select item" patch={{key:3}}/></View>')


OPEN = document(100, '<Candles data={[[96,101,94,99]]} price={ui.p} height={220}/>')


class LessonChecks(unittest.TestCase):
    def test_price_reads_live_value_with_integer_limits(self):
        for v in (90, 95, '100.0', 110):
            self.assertEqual(lesson.price({'items': [scrub(v)]}), int(float(v)))
        for v in (89, 95.5, 111, 'nan'):
            with self.subTest(v=v), self.assertRaisesRegex(RuntimeError, 'PRICE_OUTSIDE_LESSON'):
                lesson.price({'items': [scrub(v)]})

    def test_signed_amount_belongs_to_pnl_text(self):
        for p, text in [(95, '＋５０ 元'), (100, '0.00 元'), (105, '− ¥ 50'), (110, '–100')]:
            with self.subTest(p=p):
                tree = {'items': [{'type': 'text', 'label': '盈亏 ' + text}]}
                self.assertTrue(lesson.has_amount(tree, p))
                self.assertFalse(lesson.has_amount(tree, p-1))
        self.assertFalse(lesson.has_amount({'items': [
            button('盈亏 +50 元', 0, 80), {'type':'text', 'label':'回补价 50 元'},
            {'type':'text', 'label':'盈亏 -50 元'}]}, 95))

    def test_choose_only_enabled_visible_unvisited_actions_then_reading_order(self):
        # The bottom control has a visible centre but its bottom is clipped.
        event = {'frame': {'density':2, 'w':480, 'h':480}, 'tree': {'items': [
            button('关闭浮层', 20, 60), button('header', 10, 45),
            button('locked', 10, 66, True), button('clipped', 10, 210)]}}
        with self.assertRaisesRegex(RuntimeError, 'NO_VISIBLE_NEXT'):
            lesson.choose(event, set())
        event['tree']['items'].extend([button('old', 10, 70), button('right', 110, 130),
                                       button('left', 10, 130)])
        self.assertEqual(lesson.choose(event, {'old'})['label'], 'left')
        self.assertEqual(lesson.choose(event, {'old','left','right'})['label'], 'old')

    def test_opening_and_followup_require_active_price_and_controls(self):
        self.assertFalse(lesson.check_source(OPEN, True, 100, ''))
        update = document(95)
        self.assertFalse(lesson.check_source(update, False, 95, OPEN))
        self.assertTrue(lesson.check_source(update, True, 95, ''))
        self.assertTrue(lesson.check_source(update, False, 100, OPEN))
        self.assertTrue(lesson.check_source(update, False, 95, update))
        for token in ('<Scrub', '<Next', '盈亏'):
            self.assertTrue(lesson.check_source(update.replace(token, ''), False, 95, OPEN))
        self.assertTrue(lesson.check_source(document(95, '<Text>10 元 × 1 步 = 100 元盈亏</Text>'),
                                            False, 95, OPEN))

    def test_plot_tracks_the_live_price_and_signed_total_across_the_range(self):
        valid = '<Plot height={230} mark={ui.p} fn={(x) => 10*(100-x)}/>'
        self.assertFalse(lesson.check_source(document(95, valid), False, 95, OPEN))
        for invalid in (valid.replace('mark={ui.p}', 'mark={95}'), valid.replace('mark={ui.p}', ''),
                        valid.replace('100-x', 'x-100'), valid.replace('10*', ''),
                        valid.replace('10*(100-x)', '10*(100-x)+(x-90)*(x-95)*(x-100)*(x-105)*(x-110)'),
                        valid.replace('10*(100-x)', '10*(100-x)+0/(x-103)')):
            with self.subTest(graph=invalid):
                self.assertTrue(lesson.check_source(document(95, invalid), False, 95, OPEN))


class Lane(Host):
    def push(self, blob, version):
        sha, tree, _ = super().push(blob, version)
        return sha, tree, {'ns': monotonic_ns()}


class LessonSessionTests(unittest.TestCase):
    def test_selection_and_verified_press_are_consumed_once(self):
        lane, messages = Lane(), []
        pages = iter([OPEN, document(95)])

        def run(payload, publish, signal, *, timeout, turn_report):
            messages.append(payload)
            signal()
            reply = publish(dict(source=next(pages), final=True), monotonic_ns())
            self.assertTrue(reply['ok'], reply)

        bundle = lesson.tool_stream.MARK + b'function(React,require,exports){' + lesson.tool_stream.END
        build = Mock(return_value=(bundle, '', ''))
        with TemporaryDirectory() as tmp:
            session = lesson.LessonSession(lane, SimpleNamespace(run=run), build, 'goal',
                                           {'responses':[]}, Path(tmp))
            with self.assertRaises(TimeoutError):
                session.advance(monotonic())
            self.assertFalse(messages)
            lane.events.append(dict(type='selection', index=0, ns=1))
            opening = session.advance(monotonic()+1)
            self.assertEqual(opening['price'], 100)
            with self.assertRaises(TimeoutError):
                session.advance(monotonic())
            lane.touch()  # Includes a duplicate receipt for this same native press.
            prior = next(e['tree'] for e in lane.events if 'items' in e.get('tree', {}))
            prior['items'].extend([scrub(95), dict(type='text', label='盈亏 +50 元')])
            # A semantic receipt before the corresponding touch must never start a turn.
            lane.events.insert(session.cursor, lane.events[-1])
            with self.assertRaisesRegex(RuntimeError, 'NO_TOUCH'):
                session.advance(monotonic()+1)
            self.assertEqual((len(messages), build.call_count, session.revision), (1, 1, 1))
            turn = session.advance(monotonic()+1)
            self.assertEqual((turn['label'], turn['price'], turn['tap_ns']), ('Pick', 95, 3))
            self.assertEqual(len(turn['renders']), 1)
            payload = json.loads(messages[1].splitlines()[0])
            self.assertEqual(payload['current_price'], 95)
            self.assertEqual(payload['selected'], {'key':3})
            self.assertEqual(payload['current_screen'], ['盈亏 +50 元'])
            with self.assertRaises(TimeoutError):
                session.advance(monotonic())
            self.assertEqual((len(messages), build.call_count, session.revision), (2, 2, 2))
            self.assertEqual(lane.signals, [(0, 1), (0, 2)])
            self.assertFalse(lane.failures)


if __name__ == '__main__':
    unittest.main()
