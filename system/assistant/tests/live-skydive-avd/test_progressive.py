import unittest
from unittest.mock import patch

import milestones
import progressive as p


BASE="""import type {DesktopProps} from './desktopContract';
export default function Desktop(props: DesktopProps) {
    return <Stack><Ink>已选</Ink>{/* @more */}<Now/></Stack>;
}
"""


class ProgressiveTest(unittest.TestCase):
    def test_program_unchanged_around_generated_child(self):
        jsx='<Row><Ink>{String(props.data.selected)}</Ink></Row>'
        self.assertEqual(p.extend(BASE,jsx),BASE.replace('{/* @more */}',jsx))

    def test_invalid_continuations_do_not_replace_desktop(self):
        for b,d in ((BASE,'export default function Other(){}'),(BASE,'<Ink>partial'),
                    (BASE,'<Ink>{/* @more */}</Ink>'),(BASE+BASE,'<Ink/>'),
                    (BASE.replace('@more','ordinary'),'<Ink/>')):
            with self.assertRaises(milestones.InvalidStream):
                p.extend(b,d)

    def test_first_output_observed_without_synthetic_heartbeats(self):
        timing={}
        clock=p.StreamClock(timing)
        clock("")
        self.assertFalse(clock.first.is_set())
        with patch.object(p,'ns',side_effect=[701,999]):
            clock('<')
            clock('Row/>')
        self.assertEqual(timing,{'first_token_ns':701,'last_token_ns':999,'chars':6,'deltas':2})
        self.assertTrue(clock.first.is_set())

    def test_delivery_and_inference_are_separate_and_clock_error_is_conservative(self):
        ms=10**6
        times={'phase':'more','sent_ns':120*ms,'request_ns':110*ms,'first_token_ns':180*ms,
               'last_token_ns':260*ms,'completion_ns':350*ms}
        for down,up,request,tokens in [(100,130,False,False),(123,136,False,False),
                                       (150,170,True,False),(190,211,True,True),
                                       (210,257,False,False),(280,302,False,False)]:
            tap={'down_ms':down+15,'up_ms':up+15,'label':'test'}
            report={'turns':[times],'interactions':[tap]}
            p.timing_evidence(report,15*ms,4*ms)
            self.assertEqual((report['overlap'],report['tokens_overlap']),(request,tokens))

    def test_spoken_repeated_detail_values_do_not_leak_into_first_stage(self):
        facts={'flight':'Z917','from':'杭州','to':'昆明','depart':'15:31','arrive':'18:34',
               'origin':'杭州萧山机场','originCode':'HGH','originTerminal':'T3'}
        reduced=p.first_request("显示 Z917 在杭州萧山机场 HGH T3，15:31 起飞，18:34 到达",facts)
        self.assertIn("Z917",reduced)
        self.assertIn("15:31",reduced)
        for token in ('萧山机场','HGH','T3','18:34'):
            self.assertNotIn(token,reduced)

    def test_prior_checklist_not_shared_with_model(self):
        metadata={'phase':'more','final':True}
        facts=dict(flight='TEST',date='Jan 1',depart='08:00',arrive='09:00')
        with patch.object(p.milestones,'_complete',return_value='<Ink/>') as call:
            p.generate(None,None,'first',facts,{},metadata,None,base=BASE)
        user=call.call_args.args[1][1]['content']
        self.assertIn(BASE,user)
        self.assertIn('09:00',user)
        self.assertNotIn('08:00',user)

