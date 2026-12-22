"""Offline checks of card arithmetic, live input, and the region compiler contract."""
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

HERE = Path(__file__).resolve().parent
PATHS = [HERE, HERE.parent / 'live-voice-edit', HERE.parent / 'live-onboard-avd']
with patch.object(sys, 'path', [*map(str, PATHS), *sys.path]), patch.dict(sys.modules, liveui=Mock()):
    from card_cases import CASES
    import delta_lesson as lesson
    from live_followups import price


def text(label, y=68):
    return dict(type='text', label=label, y=y)


def slider(value):
    return dict(type='slider', value={'text': str(value)}, y=112)


class CardCaseTests(unittest.TestCase):
    def test_numeric_layout_extremes_and_clock(self):
        self.assertFalse(lesson.size_issue('<View style={{width:4*ui.p,height:4*(20-ui.p)}}/>',CASES['garden']))
        self.assertIn('height',lesson.size_issue('<View style={{height:16*(20-ui.p)}}/>',CASES['garden']))
        self.assertIn('width',lesson.size_issue('<View style={{width:ui.p*54}}/>',CASES['coffee']))
        with self.assertRaisesRegex(ValueError,'arrival'):
            lesson.factory(None,'<Next label="19:10到场呢" />',CASES['show'])
    def test_line_break_inside_input(self):
        text='a: <View><Text>Result</Text>\ncontrol: <Scrub/>\n</View>\nq: <Next label="问" />'
        self.assertEqual(lesson.regions(text,True)['a'],'<View><Text>Result</Text><Scrub/></View>')
        self.assertIn('</Text><Next',lesson.bind('<Text>Hello</Text>\n<Next label="问" />'))

    def test_targets_and_independent_answers(self):
        for name, opening, answers in [
            ('garden', 100, (84, 99, 84, 64, 100)),
            ('coffee', 540, (810, 1350, 1890, 1080, 540)),
            ('show', '18:30', ('18:40', '18:46', '18:23', '18:15', '18:30')),
        ]:
            case = CASES[name]
            self.assertEqual(case.expected(case.start), opening)
            self.assertEqual(tuple(map(case.expected, case.targets)), answers)
            for i, target in enumerate(case.targets):
                with self.subTest(case=name, drag=i):
                    self.assertAlmostEqual(case.lo + case.fraction(i) * (case.hi - case.lo), target)
                    self.assertEqual(case.fraction(i), case.fraction(i + len(answers)))

    def test_readout_values_and_labels_in_either_order(self):
        for name, value, labels in [
            ('garden', 6, ('面积：84 平方米', '８４㎡ · 面积', '面积 (m²) 84.00')),
            ('coffee', 4, ('总水量 1,080 克', '1080g 总水量', '总水量（克）1080')),
            ('show', 30, ('最晚出发 18:30', '18点30分 最晚出发', '最晚出发时间：１８：３０')),
        ]:
            for label in labels:
                with self.subTest(label=label):
                    self.assertTrue(CASES[name].matches({'items':[slider(value), text(label)]}, value))

    def test_wrong_readout_cannot_be_rescued_by_examples_or_partial_matches(self):
        for name, value, labels in [
            ('garden', 6, ('面积 36 ㎡，示例 84 ㎡', '面积 184', '面积 84.1', '面积 84,000')),
            ('coffee', 4, ('总水量 500 克，原计划 1080 克', '总水量 −1080 克', '1080 毫升 总水量')),
            ('show', 30, ('最晚出发 19:00（建议 18:30）', '最晚出发 18:300', '118:30 最晚出发')),
        ]:
            case = CASES[name]
            example = f'{case.result} {case.expected(value)}'
            for label in labels:
                with self.subTest(label=label):
                    self.assertFalse(case.matches({'items':[text(label)]}, value))
            self.assertFalse(case.matches({'items':[text(example, 220), slider(value)]}, value))
            self.assertFalse(case.matches({'items':[dict(type='button', label=example)]}, value))

    def test_price_uses_case_range_and_integer_step(self):
        for case in CASES.values():
            for value in (case.start, case.lo, case.hi):
                self.assertEqual(price({'items':[slider(value)]}, case), value)
            for bad in (case.lo - 1, case.hi + 1, case.start + .5, 'nan'):
                with self.subTest(case=case.id, invalid=bad), self.assertRaises(RuntimeError):
                    price({'items':[slider(bad)]}, case)

    def test_live_controls_are_retained_without_freezing_prose(self):
        for case in CASES.values():
            live = f'<Text>{case.result} {{ui.p}}</Text>'
            control = '<Scrub value={ui.p} onChange={ui.setP}/>'
            prose = f'<Text>比较{case.result}和{{ui.p}}</Text>'
            parts = {'readout':live, 'ctrl':control, 'insight':prose}
            self.assertEqual(set(lesson.retained_inputs(parts, case.result)), {'readout','ctrl'})
            parts = {'group':'<View>'+live+control+'</View>', 'insight':prose}
            self.assertEqual(lesson.retained_inputs(parts, case.result), ['group'])

    def test_compilation_and_native_mount_preserve_initial_value(self):
        module = b'function(React,require,exports){exports.default=1;'
        bundle = lesson.tool_stream.MARK + module + lesson.tool_stream.END
        for case in CASES.values():
            with self.subTest(case=case.id):
                build = Mock(return_value=(bundle, '', ''))
                source = '<Plot fn={x=>x*(20-x)} mark={ui.p}/>' if case.id=='garden' else '<Text>{ui.p}</Text>'
                result = lesson.factory(build, source, case)
                request = build.call_args.args[0]
                self.assertIn(f'useState({case.start})', request['source'])
                self.assertIn(source, request['source'])
                self.assertTrue(request['region'])
                patch_bytes = lesson.patch(1, True, {'input':result}, case.start)
                self.assertIn(f'exports.initial={case.start};'.encode(), patch_bytes)
                with self.assertRaises(ValueError):
                    lesson.factory(build, '<Candles data={ui.ohlc}/>', case)
                self.assertEqual(build.call_count, 1)

class ActionViewTests(unittest.TestCase):
    def setUp(self):
        self.base=dict(input='<View><Text>面积 {ui.p}</Text><Scrub/></View>',
                       work='<View style={{backgroundColor:"#fff"}}><View><Text>方案 {ui.p*2}</Text></View></View>',
                       q='<Next label="比较"/>')

    def test_copy_color_number_and_button_alone_are_not_a_new_view(self):
        for candidate in (self.base['work'].replace('方案','新的结果'),
                          self.base['work'].replace('#fff','#123').replace('2','3')):
            with self.assertRaisesRegex(ValueError,'Recompose'):
                lesson.require_view(self.base,dict(self.base,work=candidate,q='<Next label="查看结果"/>'),['input'])

    def test_recomposed_graph_response_must_still_use_live_input(self):
        for value in ('<Text>新文案 {ui.p}</Text>','<View><View/><View/></View>'):
            with self.assertRaises(ValueError):
                lesson.require_view(self.base,dict(self.base,work=value),['input'])
        for candidate in ('<View><Plot fn={x=>x} mark={ui.p}/></View>',
                          '<View style={{flexDirection:"row"}}><View><Text>{ui.p}</Text></View></View>'):
            lesson.require_view(self.base,dict(self.base,work=candidate),['input'])

    def test_action_dimensions_do_not_change_the_compact_card_budget(self):
        source='<View style={{height:ui.p*8}}/>'
        self.assertTrue(lesson.size_issue(source,CASES['garden']))
        self.assertFalse(lesson.size_issue(source,CASES['garden'],166))
