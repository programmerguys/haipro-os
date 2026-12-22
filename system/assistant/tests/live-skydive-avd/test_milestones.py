"""Offline wire and cancellation tests. No account, API, or device required."""
import unittest
from unittest.mock import patch
import milestones as m

A="import {Text} from 'react-native';\nexport default function Desktop(){return <Text>你好</Text>}\n"
B=A.replace("你好","下一个")
C=A.replace("你好","第三次")
SEP=m.SEPARATOR+"\n"


class Checkpoints(unittest.TestCase):
    def setUp(self):
        self.seen=[]
        self.parser=m.Splitter(lambda *args:self.seen.append(args))

    def test_both_first_frame_paths_support_real_host_actions(self):
        for intro in (m.SPOKEN_OPENING, m.instructions()):
            self.assertIn("props.openApp(app.packageName)", intro)
            self.assertIn("props.apps", intro)
            self.assertNotIn("No native access", intro)
            self.assertNotIn("ONLY allowed prop accesses", intro)

    def test_unicode_single_chars(self):
        for ch in (A+SEP+B+SEP+C).replace("\n","\r\n"):
            self.parser.push(ch)
        self.assertEqual([(n,f) for n,s,f in self.seen], [(1,False),(2,False)])
        self.parser.finish()
        self.assertIn('第三次', self.seen[-1][1])
        self.assertTrue(self.seen[-1][-1])

    def test_multiline(self):
        self.parser.push(A+SEP+B+SEP+C)
        self.assertEqual(self.seen,[(1,A,False),(2,B,False)])
        self.parser.finish()
        self.assertEqual(self.seen[-1],(3,C,True))
        with self.assertRaises(m.InvalidStream):
            self.parser.finish()

    def test_truncated_answer_never_publishes_tail(self):
        def incomplete(key, args, *, deadline, on_delta):
            on_delta(A+SEP+B)
            raise RuntimeError("INCOMPLETE_RESPONSE")
        with patch.object(m.provider,'complete',side_effect=incomplete):
            with self.assertRaises(RuntimeError):
                m.generate(None, 'create', lambda *x:self.seen.append(x), {}, 0)
        self.assertEqual(self.seen,[(1,A,False)])

    def test_whole_insert_or_reject(self):
        with self.assertRaises(m.InvalidStream):
            self.parser.push('Hello\n'+SEP)
        self.assertEqual(self.seen,[])
        with self.assertRaises(m.InvalidStream):
            m.source('function Desktop(){}')

    def test_no_sentinel_within_text_and_no_unbounded_versions(self):
        self.parser.push(A.replace("你好",m.SEPARATOR))
        self.assertFalse(self.seen)
        with self.assertRaises(m.InvalidStream):
            self.parser.finish()
        with self.assertRaises(m.InvalidStream):
            m.Splitter(lambda *x:None).push((A+SEP)*4)


    def test_stream_passes_user_request_and_checked_code_without_prior_fixture(self):
        wire = []
        def provider(key, args, *, deadline, on_delta):
            wire.append(args)
            text = A if len(wire) == 1 else B+SEP+C
            for char in text:
                on_delta(char)
            return text, {"usage":{"completion_tokens":3}}
        with patch.object(m.provider,'complete',side_effect=provider):
            initial = m.first(None, '给我新建工具', {}, 0, "UI")
            self.assertEqual(initial, A)
            self.assertEqual(len(wire[0]['messages']),2)
            self.assertNotIn(A, str(wire[0]))
            m.generate(None,'给我新建工具',lambda *x:self.seen.append(x),{},0,"UI",initial)
        self.assertEqual(wire[-1]['messages'][2]['content'], A)
        self.assertEqual(self.seen, [(1,B,False),(2,C,True)])

    def test_no_fallback_when_empty_request(self):
        with patch.object(m.provider,'complete') as call:
            with self.assertRaises(m.InvalidStream):
                m.first(None, ' ', {}, 0,'')
            call.assert_not_called()

    def test_no_silent_ticker(self):
        for source in ("setInterval(()=>{}, 500)", "setInterval(() => { // trigger render\n }, 250)"):
            self.assertIn("interval",m.review(source))
        self.assertEqual(m.review("setInterval(() => { setNow(Date.now()) }, 200)"),"")

    def test_collapsed_marks(self):
        collapsed = "const ticks = frames.map(i => ({rotate: i}));"
        self.assertIn("overlap", m.review(collapsed))
        self.assertEqual(m.review(collapsed + "place(Math.cos(a),Math.sin(a))"),"")
        self.assertEqual(m.review(collapsed + "const transform=[{translateY: 12}]"),"")

    def test_native_text_alignment_and_time_extension(self):
        self.assertTrue(m.review("<Metric value={n} style={{position:'absolute', top:0, justifyContent:'center'}} />"))
        self.assertFalse(m.review("<View style={{position:'absolute'}}><Metric value={n} /></View>"))
        self.assertIn("extension",m.review("const extra=Math.min(max, remaining + 60);"))
        self.assertFalse(m.review("const progress=Math.min(1, remaining / total);"))
