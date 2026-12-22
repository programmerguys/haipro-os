"""Offline region streaming checks. No native process, API key or network required."""
import json
from pathlib import Path
import re
import sys
from tempfile import TemporaryDirectory
from threading import Event
from time import monotonic, monotonic_ns
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

HERE = Path(__file__).resolve().parent
PATHS = [HERE, HERE.parent / 'live-voice-edit', HERE.parent / 'live-onboard-avd']
with patch.object(sys, 'path', [*map(str, PATHS), *sys.path]), patch.dict(sys.modules, liveui=Mock()):
    import delta_lesson as lesson
    from test_generative_turns import Host


LIVE = ('<View><Text>盈亏 {(100-ui.p)*10} 元</Text>'
        '<Scrub label="回补价" min={90} max={110} step={1} value={ui.p} onChange={ui.setP}/></View>')
CHART = '<Candles data={ui.ohlc} price={ui.p} height={108} />'
PICK = '<Next label="Pick" />'
ANSWER = '<Text>每股价差 {100-ui.p} 元</Text>'
QUESTION = '<Next label="为什么会亏？" />'
OPEN = f'面板：{LIVE}\n图: {CHART}\nask: {PICK}'
CHANGE = f'图: {ANSWER}\nask: {QUESTION}'


def compile_stub(doc):
    # Make the code bytes identify which region was emitted on each revision.
    body = b'function(React,require,exports){exports.id=' + json.dumps(doc['source']).encode() + b';'
    return lesson.tool_stream.MARK + body + lesson.tool_stream.END, '', ''


class RegionTests(unittest.TestCase):
    def test_boundaries_and_unicode_in_partial_arguments(self):
        one = '第一行： <Text>“试一试” 🕛</Text>'
        tail = 'price-line: <Text>盈亏</Text>'
        raw = json.dumps(dict(final=True, source=one+'\r\n'+tail))
        stream = lesson.DeltaStream()
        row, seen = {}, []
        stream.listener = lambda audit, source: seen.append((audit, source))
        for end in range(len(raw)+1):
            stream(row, raw[:end])
        self.assertTrue(seen)
        for audit, source in seen:
            self.assertIs(audit, row)
            self.assertEqual(source, one+'\r\n')
        text = one+'\r\n'+tail
        self.assertEqual(lesson.regions(one, False), {})
        self.assertEqual(lesson.regions(text, False), {'第一行':'<Text>“试一试” 🕛</Text>'})
        self.assertEqual(lesson.regions(text+'\n', False), lesson.regions(text, True))
        self.assertEqual(lesson.regions(text, True)['price-line'], '<Text>盈亏</Text>')
        self.assertEqual(lesson.regions('a: <View>\n<Text>试试</Text>\n</View>\nb: <Tex', False),
                         {'a':'<View>\n<Text>试试</Text>\n</View>'})

    def test_rejects_ambiguous_records(self):
        for text in ('', 'preamble\na: <Text/>', 'a: <View', 'a: text', 'constructor: <View/>',
                     'prototype: <View/>', '__proto__: <View/>', 'a: <View/>\na：<Text/>',
                     '\n'.join(f'r{i}: <View/>' for i in range(11))):
            with self.subTest(text=text), self.assertRaises(ValueError):
                lesson.regions(text, True)

    def test_only_bind_bare_current_price_in_plain_text_nodes(self):
        self.assertEqual(lesson.bind('<Text style={{color:"black"}}>收盘 ui.p 元</Text>'),
                         '<Text style={{color:"black"}}>收盘 {ui.p} 元</Text>')
        for source in ('<Text>{ui.p}</Text>', '<Text>{"ui.p"}</Text>',
                       '<Text>ui.price ui.p.x ui.pp</Text>', '<Next label="ui.p" />'):
            self.assertEqual(lesson.bind(source),source)

    def test_explanations_remain_editable_with_separate_readout_and_slider(self):
        parts={'sum':'<Text>盈亏 {(100-ui.p)*10} 元</Text>', 'input':'<View><Scrub /></View>',
               'explanation':'<Text>盈亏随价格 {ui.p} 改变</Text>', 'next':PICK}
        self.assertEqual(set(lesson.retained_inputs(parts)),{'sum','input'})
        self.assertEqual(lesson.retained_inputs({'combined':LIVE,'explanation':parts['explanation']}),['combined'])

    def test_plain_next_text_and_attributes(self):
        self.assertEqual(lesson.bind('<Next>怎么计算？</Next>'),'<Next label={"怎么计算？"} />')
        self.assertEqual(lesson.bind('<Next question="回补价是什么？" />'),'<Next label="回补价是什么？" />')
        self.assertEqual(lesson.bind('<Next>{ui.title}</Next>'),'<Next>{ui.title}</Next>')
        self.assertEqual(lesson.bind('<Next label="价格变化" />'),'<Next label="价格变化" />')

    def test_factory_bound_data_and_module_envelope(self):
        build = Mock(side_effect=compile_stub)
        module = lesson.factory(build, CHART)
        doc = build.call_args.args[0]
        self.assertEqual((doc['stream'], doc['region'], doc['state']), ('partial', True, {}))
        self.assertIn(json.dumps(lesson.OHLC, separators=(',', ':')),doc['source'])
        self.assertNotIn('ui.ohlc', doc['source'])
        self.assertTrue(module.startswith(b'function(React,require,exports){') and module.endswith(b'}'))
        blob = lesson.patch(2, True, {'图':module})
        self.assertNotIn(lesson.tool_stream.MARK, blob)
        self.assertIn(json.dumps('图').encode()+b':'+module, blob)
        self.assertTrue(blob.endswith(b',true,2,null,true);\n'))
        for bad in (CHART.replace('ui.ohlc', '[[0,1,2,3]]'), '<Text>{useState(3)}</Text>',
                    '<Text>10 元 × 1 步 = 100 元盈亏</Text>', '<Plot mark={ui.p} fn={x=>x}/>'):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                lesson.factory(build, bad)
        self.assertEqual(build.call_count, 1)
        with self.assertRaisesRegex(ValueError,'diagnostic'):
            lesson.factory(lambda _:(None, None, 'diagnostic'), ANSWER)
        with self.assertRaisesRegex(RuntimeError,'BAD_REGION_MODULE'):
            lesson.factory(lambda _:(b'bad', '', ''), ANSWER)


class Lane(Host):
    def __init__(self):
        super().__init__()
        self.writes = []
        self.early = Event()

    def push(self, blob, version):
        if b'__liveFloatFail(' in blob:
            return super().push(blob, version)
        match = re.search(rb',(true|false),(\d+),null,true\);\n$', blob)
        pending, turn = match[1]==b'true', int(match[2])
        self.writes.append((turn, pending, version, blob))
        if pending:
            self.early.set()
        return str(version), {'turn':turn,'complete':not pending}, {'ns':monotonic_ns()}

    def press(self, revision):
        start = len(self.events)
        super().touch()
        origin = monotonic_ns()
        for event in self.events[start:]:
            event['revision'] = revision
            if event['type']=='touch':
                event['down']['ns'] += origin
                event['up']['ns'] += origin
            tree = event.get('tree', {})
            if 'event' in tree:
                tree['event']['revision'] = revision
            if 'items' in tree:
                event['ns'] += origin
                tree['items'].append(dict(type='slider', label='回补价', value={'text':'95'}))


class StreamTests(unittest.TestCase):
    def test_each_press_can_commit_before_publish_without_replaying_previous_regions(self):
        lane, stream, build = Lane(), lesson.DeltaStream(), Mock(side_effect=compile_stub)
        report = {'responses':[]}
        client = SimpleNamespace(run=None)
        with TemporaryDirectory() as tmp:
            session = lesson.RegionSession(lane, client, build, lesson.REQUEST, report, tmp, stream)

            def run(payload, publish, signal, *, timeout, turn_report):
                turn = turn_report['id']
                signal()
                lane.early.clear()
                source = OPEN if turn==1 else CHANGE
                if turn==2:
                    state = json.loads(payload.splitlines()[0])
                    self.assertEqual((state['click'], state['price'], state['keep']), ('Pick', 'ui.p', ['面板']))
                    self.assertEqual(set(state['replace']), {'图','ask'})
                row = {'start_ns':monotonic_ns()}
                report['responses'].append(row)
                stream({'start_ns':0}, json.dumps({'source':'图: <Text>过期</Text>\n'}))
                first = source.splitlines()[0]+'\n'
                stream(row, json.dumps({'source':first}))
                self.assertTrue(lane.early.wait(2), 'renderer waited for complete arguments')
                self.assertEqual(lane.writes[-1][:2], (turn, True))
                stream(row, json.dumps({'source':first}))
                stream(row, json.dumps({'source':source+'\n'}))
                if turn==2:
                    for invalid in ('面板: <Text>丢失控件</Text>\n'+source,
                                    'unused: <View/>\n'+source, 'ask: '+QUESTION, '图: '+ANSWER):
                        self.assertFalse(publish(dict(source=invalid, final=True), monotonic_ns())['ok'])
                result = publish(dict(source=source, final=True), monotonic_ns())
                self.assertTrue(result['ok'] and result['finished'])

            client.run = run
            lane.events.append(dict(type='selection', index=0, ns=monotonic_ns()))
            opening = session.advance(monotonic()+4)
            self.assertEqual([r['keys'] for r in opening['renders']], [['面板'],['图'],['ask']])
            lane.press(opening['final_revision'])
            followup = session.advance(monotonic()+4)
            self.assertEqual([r['keys'] for r in followup['renders']], [['图'],['ask']])
            self.assertEqual([r['partial'] for r in followup['renders']], [True,False])
            self.assertEqual([w[2] for w in lane.writes], list(range(1,6)))
            self.assertEqual(build.call_count, 5)
            self.assertNotIn(b'Scrub', lane.writes[-2][3]+lane.writes[-1][3])
            self.assertNotIn(b'ui.p', lane.writes[-1][3])
            self.assertEqual(json.loads((Path(tmp)/'turn-02'/'regions.json').read_text()),
                             {'面板':LIVE, '图':ANSWER, 'ask':QUESTION})
            self.assertIsNone(stream.listener)
            self.assertFalse(lane.failures)
            with self.assertRaises(TimeoutError):
                session.advance(monotonic())
            self.assertEqual(len(report['responses']),2)

    def test_bad_preview_can_be_corrected_and_no_preview_can_still_finish(self):
        lane, stream = Lane(), lesson.DeltaStream()

        def run(payload, publish, signal, *, timeout, turn_report):
            signal()
            mixed = '面板: <View>'+LIVE+PICK+'</View>\n图: '+CHART
            stream({'start_ns':monotonic_ns()}, json.dumps({'source':mixed+'\n'}))
            self.assertFalse(publish(dict(source=mixed, final=True),monotonic_ns())['ok'])
            self.assertFalse(lane.writes)
            self.assertTrue(publish(dict(source=OPEN, final=True),monotonic_ns())['ok'])

        with TemporaryDirectory() as tmp:
            session = lesson.RegionSession(lane, SimpleNamespace(run=run), compile_stub, lesson.REQUEST,
                                           {'responses':[]}, tmp, stream)
            lane.events.append(dict(type='selection', index=0, ns=monotonic_ns()))
            done = session.advance(monotonic()+2)
            self.assertEqual(len(done['renders']),1)
            self.assertEqual(done['renders'][0]['keys'],['面板','图','ask'])
            self.assertFalse(done['renders'][0]['partial'])
            self.assertEqual(len(done['attempts']),2)
            self.assertEqual(len(lane.writes),1)

    def test_interrupted_stream_detaches_consumer_and_never_marks_preview_complete(self):
        lane, stream = Lane(), lesson.DeltaStream()

        def run(payload, publish, signal, *, timeout, turn_report):
            signal()
            stream({'start_ns':monotonic_ns()}, json.dumps({'source':'面板: '+LIVE+'\n'}))
            self.assertTrue(lane.early.wait(2))
            raise TimeoutError('model interrupted')

        with TemporaryDirectory() as tmp:
            session = lesson.RegionSession(lane, SimpleNamespace(run=run), compile_stub, lesson.REQUEST,
                                           {'responses':[]}, tmp, stream)
            lane.events.append(dict(type='selection', index=0, ns=monotonic_ns()))
            with self.assertRaisesRegex(TimeoutError, 'model interrupted'):
                session.advance(monotonic()+3)
            self.assertIsNone(stream.listener)
            self.assertEqual(lane.failures,[2])
            self.assertNotIn('final_revision',session.turns[0])
            self.assertFalse(session.history)
            self.assertFalse((Path(tmp)/'turn-01'/'screen.mdx').exists())


if __name__ == '__main__':
    unittest.main()
