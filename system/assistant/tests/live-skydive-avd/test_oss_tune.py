"""Offline GPT OSS tuning contracts. No device, login or outbound requests."""
import json
from pathlib import Path
import sys
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'live-voice-edit'))
import oss_tune


SOURCE = """export function Artwork() {
  return <Svg><Circle fill="#164520"/></Svg>
}

export function usePage(props) {
  const [mark, setMark] = useState(false)
  const save = () => props.saveData({...props.data, mark})
  return {mark, setMark, save}
}

<Canvas>
  <Artwork/>
  <Ink color="#164520">清晨</Ink>
  <Pressable onPress={ui.save}><Ink>保存</Ink></Pressable>
  <AppMenu onPress={props.openAllApps}/>
</Canvas>"""


def changes(*pairs):
    return json.dumps({'edits': [{'find': k, 'replace': v} for k, v in pairs]})


class TuneTests(unittest.TestCase):
    def setUp(self):
        provider = patch.object(oss_tune.ui_agent.provider, 'complete')
        self.complete = provider.start()
        self.addCleanup(provider.stop)
        self.key = object()
        self.channel = object()
        self.limit = time.monotonic() + 10
        self.times = dict(request_ns=101, first_code_ns=150, completion_ns=1000101,
                          warm_connection=True, usage={'total_tokens': 66, 'extra': 'hidden'},
                          raw='hidden')
        self.complete.return_value = changes(('清晨', '原野')), self.times

    def run_edit(self, **kw):
        opts = dict(request='更改标题', current=SOURCE, deadline=self.limit, channel=self.channel)
        return oss_tune.edit(self.key, **dict(opts, **kw))

    def test_disambiguate_only_after_rejection(self):
        src='<Ink size={35}>one</Ink>\n<Ink size={35}>two</Ink>'
        self.complete.return_value=changes(('@L2-2','<Ink size={39}>two</Ink>')),self.times
        with self.assertRaisesRegex(oss_tune.EditFailure,'OSS_INVALID_ANCHOR'):
            self.run_edit(current=src)
        changed,info=self.run_edit(current=src,issue='OSS_INVALID_ANCHOR')
        self.assertTrue(info['indexed'])
        self.assertIn('@L2|<Ink',self.complete.call_args.args[1]['messages'][-1]['content'])
        self.assertEqual(changed,src.replace('35}>two','39}>two'))

    def test_edit_does_not_touch_duplicate_value_elsewhere(self):
        color = 'color="#164520"'
        self.complete.return_value = changes((color, 'color="#5C6980"')), self.times
        source, metrics = self.run_edit(request='把标题改成灰蓝色')
        self.assertEqual(source, SOURCE.replace(color, 'color="#5C6980"'))
        self.assertIn('fill="#164520"', source)
        self.complete.assert_called_once()
        self.assertIs(self.complete.call_args.args[0], self.key)
        payload = self.complete.call_args.args[1]
        self.assertEqual(payload['model'], 'gpt-oss-120b')
        self.assertTrue(payload['response_format']['json_schema']['strict'])
        self.assertEqual(self.complete.call_args.kwargs, dict(deadline=self.limit, channel=self.channel))
        self.assertEqual(metrics['calls'], 1)
        self.assertEqual(metrics['first_code_ns'], 150)
        self.assertEqual(metrics['model_ms'], 1.0)
        self.assertEqual(metrics['touched_lines'], 1)
        self.assertEqual(metrics['usage'], {'total_tokens': 66})
        self.assertNotIn('hidden', str(metrics))
        self.assertLessEqual(metrics['start_ns'], metrics['end_ns'])

    def test_multi_edit_is_relative_to_one_snapshot(self):
        self.complete.return_value = changes(('清晨', '保存'), ('保存','清晨')), self.times
        source, metrics = self.run_edit()
        self.assertEqual(source, SOURCE.replace('清晨','x1').replace('保存','清晨').replace('x1','保存'))
        self.assertEqual(metrics['touched_lines'], 2)

    def test_no_retry_then_explicit_retry_against_latest_source(self):
        self.complete.return_value = changes(('清晨', '更早'), ('#164520', '#123')), self.times
        with self.assertRaisesRegex(oss_tune.EditFailure, '^OSS_INVALID_ANCHOR$') as error:
            self.run_edit()
        self.assertEqual(error.exception.metrics['model_ms'], 1.0)
        self.complete.assert_called_once()
        latest = SOURCE.replace('清晨','初见')
        n, line=next((i,v) for i,v in enumerate(latest.splitlines(),1) if '初见' in v)
        self.complete.return_value = changes((f'@L{n}-{n}',line.replace('初见','秋天'))), self.times
        out, _ = self.run_edit(current=latest, issue=str(error.exception))
        msg = self.complete.call_args.args[1]['messages'][-1]['content']
        self.assertIn('OSS_INVALID_ANCHOR', msg)
        self.assertIn('\n'.join(f'@L{i}|{s}' for i,s in enumerate(latest.split('\n'),1)), msg)
        self.assertNotIn('清晨', msg)
        self.assertEqual(out, latest.replace('初见','秋天'))
        self.assertEqual(self.complete.call_count, 2)

    def test_bad_patches_fail_as_one_transaction(self):
        for raw, reason in (
            ('not-json', 'INVALID_JSON'),
            ('{"edits":[],"edits":[]}', 'INVALID_JSON'),
            (changes(), 'NO_CHANGE'),
            (changes(('清晨','清晨')), 'NO_CHANGE'),
            (changes(('月亮','土地')), 'INVALID_ANCHOR'),
            (changes(('@imports','import x from "y"')), 'INVALID_ANCHOR'),
            (changes(('清晨','天空'),('晨','云')), 'OVERLAP'),
            (changes((SOURCE,'<Canvas/>')), 'REPLACE_TOO_LARGE'),
            (changes(('<Artwork/>','')), 'BINDING_REMOVED'),
            (changes(('function usePage', 'function renamed')), 'BINDING_REMOVED'),
            (changes(('props.saveData','unused')), 'BINDING_REMOVED'),
            (changes(('onPress={ui.save}', '')), 'BINDING_REMOVED'),
        ):
            with self.subTest(reason=reason):
                self.complete.return_value = raw, self.times
                with self.assertRaisesRegex(RuntimeError, '^OSS_'+reason+'$'):
                    self.run_edit()

    def test_bad_input_never_calls_model(self):
        for invalid in (dict(request=' '), dict(current=''), dict(current=None),
                        dict(deadline=0), dict(deadline=None), dict(deadline=float('nan'))):
            with self.assertRaises(oss_tune.EditFailure) as error:
                self.run_edit(**invalid)
            self.assertEqual(error.exception.metrics['calls'], 0)
        self.complete.assert_not_called()

    def test_step_links_math_visible_labels_and_screen_reader(self):
        original = """<Canvas>
<Pressable onPress={() => ui.move(-12)} accessibilityLabel="减少12厘米">
  <Ink>−12 厘米</Ink>
</Pressable>
<Pressable accessibilityLabel={'增加12厘米'} onPress={() => ui.move(+12)}>
  <Ink>{'+ 12 厘米'}</Ink>
</Pressable>
</Canvas>"""
        request = '把步长改为四厘米'
        math = (('move(-12)', 'move(-4)'), ('move(+12)', 'move(+4)'))
        text = (('−12 厘米', '−4 厘米'), ('+ 12 厘米', '+ 4 厘米'))
        spoken = (('减少12厘米', '减少4厘米'), ('增加12厘米', '增加4厘米'))
        for edits in (math, text, math + text, math + spoken, math + text + spoken[:1]):
            self.complete.return_value = changes(*edits), self.times
            with self.subTest(edits=edits), self.assertRaisesRegex(RuntimeError, 'OSS_STEP_INCONSISTENT'):
                self.run_edit(request=request, current=original)
        self.complete.return_value = changes(*(math + text + spoken)), self.times
        out, _ = self.run_edit(request=request, current=original, issue='OSS_STEP_INCONSISTENT')
        self.assertEqual(out, original.replace('12', '4'))
        messages = self.complete.call_args.args[1]['messages']
        self.assertIn('Markdown list', messages[0]['content'])
        self.assertIn('accessibilityLabel', messages[-1]['content'])
        self.assertNotIn('OSS_STEP_INCONSISTENT', out)

    def test_step_shared_binding_and_unchanged_neighbor(self):
        doc = """export function usePage(props) {
  const delta=17
  return {delta}
}

<Canvas>
<Pressable onPress={()=>ui.move(ui.delta)} accessibilityLabel="加17"><Ink>+17</Ink></Pressable>
<Pressable onPress={()=>ui.other(17)} accessibilityLabel="减17"><Ink>-17</Ink></Pressable>
</Canvas>"""
        self.complete.return_value = changes(('delta=17', 'delta=6')), self.times
        with self.assertRaisesRegex(RuntimeError, 'OSS_STEP_INCONSISTENT'):
            self.run_edit(request='把步长改为六', current=doc)
        self.complete.return_value = changes(('delta=17','delta=6'), ('加17','加6'), ('+17','+6')), self.times
        out, _ = self.run_edit(request='把第一个按钮步长改为六', current=doc)
        self.assertIn('减17', out)

    def test_title_preserves_live_name_and_has_no_exposed_quotes(self):
        doc = SOURCE.replace('清晨', '{ui.daily.choice}')
        for value, reason in [('"速览"','OSS_DYNAMIC_TITLE_LOST'),('速览','OSS_DYNAMIC_TITLE_LOST')]:
            self.complete.return_value = changes(('{ui.daily.choice}',value)), self.times
            with self.assertRaisesRegex(RuntimeError, reason):
                self.run_edit(request='更改主标题为速览',current=doc)
        self.complete.return_value = changes(('清晨','"速览"')), self.times
        with self.assertRaisesRegex(RuntimeError,'OSS_QUOTED_TITLE'):
            self.run_edit(request='标题修改成速览')
        self.complete.return_value = changes(('{ui.daily.choice}','速览</Ink><Ink>{ui.daily.choice}')), self.times
        out, _ = self.run_edit(request='给桌面加一个主标题',current=doc)
        self.assertIn('<Ink>{ui.daily.choice}</Ink>', out)
        self.complete.return_value = changes(('清晨','{"速览"}')), self.times
        self.run_edit(request='主标题修改为速览')

    def test_literal_quotes_on_buttons_only_when_requested(self):
        doc='<Pressable><Ink>关闭</Ink></Pressable>'
        new=doc.replace('关闭','"离开"')
        self.assertEqual(oss_tune._consistency('按钮文案改为离开',doc,new),'OSS_QUOTED_TITLE')
        self.assertIsNone(oss_tune._consistency('按钮文案改为带引号的离开',doc,new))

    def test_button_synchronizes_visible_spoken_and_conditional_text(self):
        doc = SOURCE.replace('<Pressable onPress={ui.save}><Ink>保存</Ink>',
            """<Pressable accessibilityLabel="存入草稿" onPress={ui.save}>
  <Ink>{ui.busy ? '存入中' : '存入'}</Ink>""")
        audible = ('存入草稿','写入草稿')
        idle = ("'存入'", "'写入'")
        active = ('存入中','写入中')
        for edits, reason in [((audible,), 'VISIBLE_UNCHANGED'), ((idle,active), 'A11Y_STALE'),
                              ((audible,idle), 'STATE_STALE')]:
            self.complete.return_value = changes(*edits), self.times
            with self.subTest(edits=edits), self.assertRaisesRegex(RuntimeError, 'OSS_BUTTON_'+reason):
                self.run_edit(request='把按钮文案改为写入', current=doc)
        self.complete.return_value = changes(audible,idle,active), self.times
        result, _ = self.run_edit(request='把按钮文案改为写入',current=doc)
        self.assertEqual(result, doc.replace('存入','写入'))
        self.complete.return_value = changes(audible), self.times
        self.run_edit(request='只调整按钮的无障碍标签文案',current=doc)

    def test_external_step_handler_ignores_numbers_in_style_and_interpolation(self):
        doc = """export function usePage(props) {
  const go=()=>setValue(v=>v+14)
  return {go, unit:'步'}
}

<Canvas>
  <Pressable onPress={ui.go} style={{padding:14}} accessibilityLabel={`增加14${ui.unit}`}>
    <Ink>
      +14
    </Ink>
  </Pressable>
</Canvas>"""
        math = ('v+14', 'v+23')
        visible = ('+14\n', "{'+ 23'}\n")
        spoken = ('增加14', '增加23')
        for edits in ((math,), (math, visible), (math, spoken)):
            self.complete.return_value = changes(*edits), self.times
            with self.subTest(edits=edits), self.assertRaisesRegex(RuntimeError, 'STEP_INCONSISTENT'):
                self.run_edit(request='把每次步长改为二十三', current=doc)
        self.complete.return_value = changes(math, visible, spoken), self.times
        result, _ = self.run_edit(request='修改每次步长', current=doc)
        self.assertIn('padding:14', result)
        self.assertIn('增加23', result)

    def test_spoken_prefix_and_conditional_suffixed_text_are_linked(self):
        doc = """<Canvas>
<Pressable accessibilityLabel="领取" onPress={ui.take}>
  <Ink>{ui.count > 0 ? '领取 3 份' : '已完成'}</Ink>
</Pressable>
</Canvas>"""
        text = (("'领取 3 份'", "'再试一次'"), ("'已完成'", "'再试一次'"))
        self.complete.return_value = changes(*text), self.times
        with self.assertRaisesRegex(RuntimeError, 'OSS_BUTTON_A11Y_STALE'):
            self.run_edit(request='按钮文字改为再试一次', current=doc)
        self.complete.return_value = changes(*text, ('"领取"', '"再试一次"')), self.times
        out, _ = self.run_edit(request='按钮文字改为再试一次', current=doc)
        self.assertNotIn('领取', out)

    def test_unrelated_visual_changes_do_not_require_label_edits(self):
        self.complete.return_value = changes(('#164520"/>','#135137"/>')), self.times
        self.run_edit(request='修改标题旁边按钮的颜色')

    def test_provider_errors_are_sanitized(self):
        for failure, reason in ((RuntimeError('CEREBRAS_429_secrettext'),'CEREBRAS_429'),
                                (TimeoutError('secrettext'),'OSS_TIMEOUT'),
                                (ValueError('secrettext'),'OSS_PROVIDER_ERROR')):
            self.complete.side_effect = failure
            with self.assertRaisesRegex(oss_tune.EditFailure, '^' + reason + '$') as error:
                self.run_edit()
            self.assertNotIn('secrettext', str(error.exception.metrics))
            self.assertEqual(error.exception.metrics['calls'], 1)

    def test_no_edit_past_deadline(self):
        with patch.object(oss_tune.time, 'monotonic', side_effect=[10, 21]):
            with self.assertRaisesRegex(RuntimeError, '^OSS_TIMEOUT$'):
                self.run_edit(deadline=20)
        self.complete.assert_called_once()


if __name__ == '__main__':
    unittest.main()
