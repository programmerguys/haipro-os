"""Threaded, offline contract tests for independent tools and partial MDX publication.

Exercise the real scheduler, stream, generation loop and module packaging. Only
the native endpoint, TypeScript subprocess and remote transport are doubles.
"""
from collections import Counter
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event, Lock, Thread
from types import SimpleNamespace
from unittest.mock import Mock, patch
import json
import re
import sys
import unittest

HERE = Path(__file__).resolve().parent
PATHS = [HERE, HERE.parent / 'live-onboard-avd', HERE.parent / 'live-voice-edit']
with patch.object(sys, 'path', [*map(str, PATHS), *sys.path]), patch.dict(sys.modules, cerebras_patch=Mock()):
    import tool_stream as flow

LABELS = ['人数', '乘客', '总账']
HEADER = b'/* host */'
TAIL = '\n\n<View><Pressable onPress={ui.inc}><Text>{ui.n}</Text></Pressable></View>'
WAIT = 3


def first(i):
    return ('export function usePage() { const [n,set]=useState(0); return {n,inc:()=>set(v=>v+1)} }'
            '\n\n<View><Text>' + LABELS[i] + '</Text></View>')


def build(source):
    doc = source['source'] if isinstance(source, dict) else source
    bundle = HEADER + flow.MARK + b'function(React,require,exports){exports.source='
    return bundle + json.dumps(doc).encode() + b';' + flow.END, doc, ''


build.header = HEADER


class Surface:
    """The native selection file is a cumulative event journal, not the active index."""
    def __init__(self):
        self.mode = 'on_demand'
        self.rows = []
        self.closed = False
        self.warm = Event()
        self.trigger = None
        self.commits = []
        self.previews = [Event() for _ in LABELS]
        self.slots = [dict(complete=False, failed=False, samples=0) for _ in LABELS]
        self.revision = 0
        self.lock = Lock()

    def select(self, *indices):
        with self.lock:
            for i in indices:
                self.rows.append(dict(index=i, ns=100+len(self.rows)))

    def read(self, name, *, raw=False):
        with self.lock:
            if name == 'buttons.json':
                return [dict(label=v, ns=50, index=i) for i,v in enumerate(LABELS)]
            if name == 'generation-mode':
                return self.mode
            if name == 'closed':
                return 'CLOSED' if self.closed else ''
            if name == 'selections.json':
                return self.rows.copy()
            if name == 'tree.json':
                return dict(revision=self.revision, slot=self.rows[-1]['index'] if self.rows else -1,
                            slots=self.slots.copy(), items=[])
            if name == 'frame.json':
                return dict(ms=self.revision)
            raise AssertionError(name)

    def write(self, name, data):
        if name == 'trigger':
            self.trigger = json.loads(data)['widgets']
        elif (name,data) != ('mic','off'):
            raise AssertionError(name)

    def publish(self, code, *, split=False):
        if not split:
            assert code.startswith(HEADER+b'\n;globalThis.__liveFloatStart(')
            assert code.endswith(b',-1,null);\n')
            self.warm.set()
        else:
            assert self.warm.is_set()
            m = re.fullmatch(rb'\n;globalThis\.__liveFloatMount\((\d+),function\(React,require,exports\)\{exports.source=(.+);\},(true|false)\);\n',code)
            if m:
                i,doc,phase = int(m[1]),json.loads(m[2]),'partial' if m[3]==b'true' else 'complete'
            else:
                failure = re.fullmatch(rb'\n;globalThis\.__liveFloatFail\((\d+)\);\n',code)
                assert failure, code[:100]
                i,doc,phase = int(failure[1]),None,'failed'
            with self.lock:
                self.revision += 1
                self.commits.append((i,phase,doc))
                self.slots[i] = dict(complete=phase=='complete',failed=phase=='failed',
                                     samples=self.slots[i]['samples']+int(doc is not None))
                if phase=='partial':
                    self.previews[i].set()
        return flow.f.digest(code)


class DesignGuideTests(unittest.TestCase):
    def test_style_brief_shared_without_crossing_delivery_boundaries(self):
        def asset(name):
            return (HERE / 'float-js' / (name + '.md')).read_text().strip()

        for phase in ('single-tool', 'author', 'stream', 'append'):
            with self.subTest(phase=phase):
                guide = flow.f.guide_for(phase)
                self.assertTrue(guide.startswith(asset('mini-app').split('{{COMPONENTS}}')[0]))
                self.assertNotIn('{{PRIMITIVES}}', guide)
                self.assertNotIn('{{COMPONENTS}}', guide)
                for component in json.loads((HERE / 'float-js/components.json').read_text()):
                    self.assertIn(component + '(', guide)
                tokens = json.loads((HERE / 'float-js/primitives.json').read_text())
                for group in tokens.values():
                    for name in group:
                        self.assertIn(name, guide)
                self.assertEqual(guide.count(asset(phase)), 1)
                self.assertEqual(asset('single-tool') in guide, phase in ('single-tool', 'author'))
                self.assertEqual(asset('author') in guide, phase == 'author')
                if phase == 'append':
                    self.assertNotIn('export function usePage', guide)

    def test_repairs_preserve_stream_and_follow_real_diagnostic(self):
        hints = flow.f.repair_guide('<Text includeFontPadding={false}/>', 'TS2322', True)
        self.assertIn('逐字保留', hints)
        self.assertIn('includeFontPadding', hints)
        other = flow.f.repair_guide('<Text/>', 'TS7006', False)
        self.assertIn('默认值', other)
        self.assertNotIn('逐字保留', other)
        self.assertNotIn('includeFontPadding', other)
        self.assertNotIn('amount', flow.f.repair_guide('', 'TS7053', False))

    def test_single_guide_does_not_supply_business_fields_or_a_widget(self):
        guide = flow.f.guide_for('single-tool')
        self.assertIn('export function usePage()', guide)
        self.assertNotRegex(guide, r'ui\.[A-Za-z_$]|<Pressable\b|useState\s*\(|toFixed\(2\)')
        self.assertNotIn('分账', guide)


class PrefixTests(unittest.TestCase):
    def test_tag_boundaries_and_repair_are_append_only(self):
        seen = []
        stream = flow.Stream(lambda doc,at: seen.append(doc))
        raw = chr(96)*3+'mdx\n'+first(0).removeprefix('export ')+TAIL+'\n'+chr(96)*3
        for char in raw:
            stream.feed(1,char)
        self.assertEqual(seen,[first(0),first(0)+TAIL])
        self.assertTrue(stream.accept(first(0)))
        self.assertFalse(stream.accept(first(0)))
        stream.feed(2,first(1)+TAIL)
        self.assertEqual(len(seen),2)
        self.assertTrue(stream.incompatible(first(1)+TAIL))
        stream.feed(3,first(0)+TAIL)
        self.assertTrue(stream.accept(seen[-1]))
        self.assertFalse(stream.accept(first(0)))
        self.assertEqual(stream.published_source,first(0)+TAIL)

    def test_stream_projects_only_closers_without_pinning_future_content(self):
        seen=[]
        stream=flow.Stream(lambda doc,at: seen.append(doc),implicit=True)
        root=first(2).removesuffix('</View>')
        with patch.object(flow,'ns',side_effect=[100_000_000,200_000_000,300_000_000]):
            stream.feed(1,root+'<Pressable onPress={ui.')
            self.assertEqual(seen,[root])
            self.assertEqual(stream.suffix[root],'</View>')
            self.assertTrue(stream.accept(root))
            stream.feed(1,'inc}><Text>{ui.n}')
            next_source=root+'<Pressable onPress={ui.inc}><Text>{ui.n}'
            self.assertEqual(seen[-1],next_source)
            self.assertEqual(stream.suffix[next_source],'</Text></Pressable></View>')
            self.assertTrue(stream.accept(next_source))
            stream.feed(1,'</Text></Pressable></View>')
            self.assertFalse(stream.incompatible(stream.text))
            self.assertTrue(stream.incompatible(first(1)))

    def test_no_half_nested_tree_or_hookless_output(self):
        seen = []
        stream = flow.Stream(lambda doc,at: seen.append(doc))
        stream.feed(1,'<View>missing</View>')
        stream.feed(2,first(0).replace('<View>','<View><View>'))
        stream.feed(2,'</Vi')
        self.assertEqual(seen,[])
        stream.feed(2,'ew>')
        self.assertEqual(len(seen),1)


class ToolTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.surface = Surface()
        self.report = {}
        self.starts = [Event() for _ in LABELS]
        self.release = [Event() for _ in LABELS]
        self.calls = Counter()
        self.channels = {}
        self.failure = set()
        self.stale = Event()
        self.group = None
        provider = SimpleNamespace(MODEL='gpt-oss-120b', complete=self.generate, SpeechConnection=Mock)
        for owner,key,value in [
            (flow.f.ui_agent,'provider',provider),
            (flow.f,'read',self.surface.read), (flow.f,'write',self.surface.write),
            (flow.f,'publish',self.surface.publish),
            (flow.f.sp,'Popen',Mock(side_effect=AssertionError('No external process allowed'))),
        ]:
            p = patch.object(owner,key,value)
            p.start()
            self.addCleanup(p.stop)
        self.addCleanup(self.shutdown)

    def shutdown(self):
        for event in self.release:
            event.set()
        if self.group:
            self.group.close()

    def generate(self, key, body, *, channel, on_delta, **kwargs):
        i = LABELS.index(json.loads(body['messages'][1]['content'])['request'])
        self.assertTrue(body['stream'])
        self.calls[i] += 1
        self.channels[i] = channel
        prefix = first(i)
        on_delta(prefix[:-3])
        on_delta(prefix[-3:])
        self.starts[i].set()
        if not self.release[i].wait(WAIT):
            raise RuntimeError('provider not released')
        if i in self.failure:
            raise RuntimeError('failed slot '+str(i))
        on_delta(TAIL)
        return prefix+TAIL, {}

    def start(self,mode='on_demand'):
        self.surface.mode=mode
        self.group=flow.ToolGroup([(v,dict(label=v)) for v in LABELS],dict(rows=[]),build,None,
                                  self.folder,self.report,lambda:not self.stale.is_set())
        self.assertTrue(self.surface.warm.wait(WAIT))
        return self.group

    def test_parallel_requests_all_in_flight_before_releasing_any(self):
        group=self.start('parallel')
        # Each fake transport blocks before its final chunk. A serial scheduler
        # cannot reach the three in-flight requests at this barrier.
        for event in self.starts:
            self.assertTrue(event.wait(1))
        self.assertEqual(len({id(v) for v in self.channels.values()}),3)
        self.assertEqual(self.calls,{0:1,1:1,2:1})
        self.assertEqual(self.surface.commits,[])
        self.surface.select(2)
        self.assertTrue(self.surface.previews[2].wait(WAIT))
        self.assertEqual(self.surface.commits,[(2,'partial',first(2))])
        for i in (1,0,2):
            self.release[i].set()
            group.state[i].future.result(timeout=WAIT)
        self.assertEqual(group.activate(WAIT),2)
        self.surface.select(1,0,2)
        self.assertEqual([group.activate(WAIT) for _ in range(3)],[1,0,2])
        self.assertEqual(self.calls,{0:1,1:1,2:1})
        self.assertIn('model_closed_ns',self.report)
        for i in range(3):
            self.channels[i].close.assert_called()
            self.assertTrue(self.surface.slots[i]['complete'])
            self.assertEqual(self.report['widgets'][i]['renders'][-1]['phase'],'complete')
            self.assertEqual([doc for slot,phase,doc in self.surface.commits
                              if slot==i and phase=='complete'],[first(i)+TAIL])

    def test_parallel_cached_error_is_local_and_no_hidden_tool_is_mounted(self):
        self.failure.add(1)
        group=self.start('parallel')
        for event in self.starts:
            self.assertTrue(event.wait(1))
        for event in self.release:
            event.set()
        for state in group.state:
            state.future.result(timeout=WAIT)
        self.assertEqual(self.surface.commits,[])
        self.surface.select(1,0,2,1)
        with self.assertRaisesRegex(RuntimeError,'failed slot 1'):
            group.activate(WAIT)
        self.assertEqual([group.activate(WAIT) for _ in range(2)],[0,2])
        with self.assertRaisesRegex(RuntimeError,'failed slot 1'):
            group.activate(WAIT)
        self.assertEqual(self.calls,{0:1,1:1,2:1})
        self.assertEqual([(i,p) for i,p,_ in self.surface.commits],
                         [(1,'failed'),(0,'complete'),(2,'complete')])
        self.assertFalse(group.error)

    def test_incomplete_preview_is_not_rendered_or_mistaken_for_failure(self):
        group=self.start()
        def preflight(doc):
            if isinstance(doc,dict) and doc['source']==first(0):
                return None,None,'MDX_PARSE'
            return build(doc)
        group.build=preflight
        self.surface.select(0)
        self.assertTrue(self.starts[0].wait(WAIT))
        self.release[0].set()
        self.assertEqual(group.activate(WAIT),0)
        self.assertEqual(self.report['widgets'][0]['skipped'],['MDX_PARSE'])
        self.assertEqual(self.calls,{0:1})
        self.assertTrue(all(doc==first(0)+TAIL for i,phase,doc in self.surface.commits))
        self.assertEqual(self.surface.commits[-1],(0,'complete',first(0)+TAIL))

    def test_on_demand_incremental_switch_and_reentry(self):
        group=self.start()
        self.assertIsNone(group.activate(.05))
        self.assertEqual(self.calls,{})
        self.surface.select(1,-1,0,1)
        for i in (1,0):
            self.assertTrue(self.surface.previews[i].wait(WAIT))
        self.assertEqual(self.calls,{1:1,0:1})
        self.assertFalse(self.starts[2].is_set())
        self.assertFalse(self.surface.slots[1]['complete'])
        self.release[0].set()
        self.assertTrue(group.state[0].done.wait(WAIT))
        self.assertFalse(group.state[1].done.is_set())
        self.release[1].set()
        self.assertEqual([group.activate(WAIT) for _ in range(3)],[1,0,1])
        self.surface.select(0)
        self.assertEqual(group.activate(WAIT),0)
        self.assertEqual([v['reused'] for v in self.report['visits']],[False,False,True,True])
        self.assertEqual(self.report['order'],[1,0])
        self.assertEqual(self.calls,{1:1,0:1})
        self.assertFalse((self.folder/'tool-2').exists())
        for i in (1,0):
            records=[(p,d) for slot,p,d in self.surface.commits if slot==i]
            self.assertEqual(records[0],('partial',first(i)))
            self.assertEqual(records[-1],('complete',first(i)+TAIL))
            self.assertTrue(all(new.startswith(old) for (_,old),(_,new) in zip(records,records[1:])))
            self.assertEqual(sum(p=='complete' for p,_ in records),1)
            self.assertEqual(self.report['widgets'][i]['calls'][0]['chunks'],3)

    def test_broken_slot_does_not_cancel_another_stream(self):
        self.failure.add(1)
        group=self.start()
        self.surface.select(1,2)
        self.assertTrue(self.surface.previews[1].wait(WAIT))
        self.assertTrue(self.surface.previews[2].wait(WAIT))
        self.release[1].set()
        with self.assertRaisesRegex(RuntimeError,'failed slot 1'):
            group.activate(WAIT)
        self.assertEqual(self.surface.commits[-1],(1,'failed',None))
        self.release[2].set()
        self.assertEqual(group.activate(WAIT),2)
        self.assertTrue(self.surface.slots[2]['complete'])
        self.assertFalse(group.error)

    def test_stale_screen_cannot_mount_a_late_completion(self):
        group=self.start()
        self.surface.select(2)
        self.assertTrue(self.surface.previews[2].wait(WAIT))
        self.stale.set()
        self.release[2].set()
        with self.assertRaisesRegex(RuntimeError,'STALE_SCREEN'):
            group.activate(WAIT)
        self.assertEqual(self.surface.commits,[(2,'partial',first(2))])

    def test_closed_surface_drops_a_backlog_without_dispatching(self):
        group=self.start()
        with self.surface.lock:
            self.surface.rows=[dict(index=n,ns=100+n) for n in (0,1,2)]
            self.surface.closed=True
        self.assertTrue(group.state[0].done.wait(WAIT))
        self.assertEqual(group.error,'SESSION_ENDED')
        self.assertEqual(self.report['order'],[])
        self.assertEqual(self.calls,{})
        self.assertEqual(self.surface.commits,[])

    def test_closed_device_prevents_further_publication(self):
        group=self.start()
        self.surface.select(1)
        self.assertTrue(self.surface.previews[1].wait(WAIT))
        self.surface.closed=True
        self.assertTrue(group.state[1].done.wait(WAIT))
        self.release[1].set()
        group.state[1].future.result(timeout=WAIT)
        with self.assertRaisesRegex(RuntimeError,'SESSION_ENDED'):
            group.activate(WAIT)
        self.assertEqual(self.surface.commits,[(1,'partial',first(1))])

    def test_invalid_indices_and_unknown_mode_never_dispatch(self):
        with self.assertRaisesRegex(RuntimeError,'BAD_GENERATION_MODE'):
            self.start('invalid')
        group=self.start()
        self.surface.select(3)
        self.assertTrue(group.state[0].done.wait(WAIT))
        self.assertEqual(group.error,'WRONG_SELECTION')
        self.assertEqual(self.calls,{})

    def test_close_wakes_waiter_during_generation(self):
        group=self.start()
        self.surface.select(1)
        self.assertTrue(self.surface.previews[1].wait(WAIT))
        waiting=Event()
        done=group.state[1].done
        original=done.wait
        errors=[]
        def watched(timeout):
            waiting.set()
            return original(timeout)
        def visit():
            try:
                group.activate(WAIT)
            except RuntimeError as exc:
                errors.append(str(exc))
        with patch.object(done,'wait',watched):
            waiter=Thread(target=visit,daemon=True)
            waiter.start()
            try:
                self.assertTrue(waiting.wait(WAIT))
                # Model a transport that promptly exits when its channel closes.
                self.channels[1].close.side_effect=self.release[1].set
                group.close()
                waiter.join(.5)
                self.assertFalse(waiter.is_alive(),'close() left activate() blocked')
                self.assertEqual(errors,['SESSION_ENDED'])
                self.assertEqual(self.surface.commits,[(1,'partial',first(1))])
                self.assertIsNone(group.key)
            finally:
                done.set()
                waiter.join(WAIT)


class CatalogStreamTests(unittest.TestCase):
    def test_native_component_boundary_preserves_real_events(self):
        head = 'export function usePage() {const [v,set]=useState(3);return {v,set}}\n\n<View>'
        control = '<StepControl value={ui.v} onChange={ui.set} />'
        self.assertIsNone(flow.project(head + control[:-1]))
        part = flow.project(head + control + '<MetricValue label="')
        self.assertEqual(part.document, head + control + '</View>')


if __name__=='__main__':
    unittest.main()
