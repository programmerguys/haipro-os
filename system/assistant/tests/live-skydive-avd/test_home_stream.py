from concurrent.futures import Future
import unittest
import home_stream

START = """import type {DesktopProps} from './desktopContract';
export default function Desktop(props:DesktopProps){
  return (<Stack><Ink>09:23</Ink>"""


class PrefixTests(unittest.TestCase):
    def test_across_delta_boundary(self):
        stream = home_stream.Prefix()
        for part in (START, '{/', '* @li', 've */}<Row>', '<Now/>'):
            stream.push(part)
        early = stream.await_candidate(Future())
        self.assertTrue(early.startswith(START))
        self.assertIn('</Ink></Stack>)', early)
        self.assertNotIn('Now', early)

    def test_complete_source_wins_the_race(self):
        stream = home_stream.Prefix()
        stream.push(START+'{/* @live */}<Now/></Stack>);}')
        done = Future()
        done.set_result('done')
        self.assertIsNone(stream.await_candidate(done))
        self.assertEqual(stream.stats["result"], "coalesced")

    def test_an_incomplete_callback_is_never_a_prefix(self):
        stream = home_stream.Prefix()
        stream.push(START+'<Tile onPress={()=>{/* @live */}')
        self.assertIsNone(stream.await_candidate(Future()))
        self.assertEqual(stream.stats["result"], "prefix_incomplete")

    def test_no_marker_produces_no_intermediate_build(self):
        stream = home_stream.Prefix()
        done = Future()
        done.set_result('done')
        self.assertIsNone(stream.await_candidate(done))
        self.assertEqual(stream.stats["result"], "no_boundary")
