"""Wire guards and timing semantics. No network or device access."""
from concurrent.futures import Future
from unittest import TestCase
import bridge
import early
import steer
from measure import MeasurementError


def settled():
    f = Future()
    f.set_result(None)
    return f


class Offers(TestCase):
    def test_requires_real_audio(self):
        for allow in (True,False):
            v = early.Voice(allow)
            with self.assertRaises(MeasurementError):
                v.emit({"type":"PANEL_PARTIAL","text":"incomplete"})
        stream = bridge.Bridge(1).run(b'12', early=True)
        with self.assertRaises(RuntimeError):
            stream._forward(dict(type="PANEL_PARTIAL"),lambda _:None)

    def test_early_offer_never_satisfies_final(self):
        v = steer.Voice()
        for kind in ["SPEECH_START", "RTC_AUDIO", "PANEL_PARTIAL", "PANEL_PARTIAL"]:
            v.emit(dict(type=kind,text="earliest"))
        self.assertEqual(v.claim(0,timeout=0).requests,("earliest",))
        self.assertIsNone(v.request)
        v.emit(dict(type="SPEECH_END"))
        with self.assertRaises(MeasurementError):
            v.take(timeout=0)
        v.emit(dict(type="PANEL",text="new goal"))
        with self.assertRaisesRegex(MeasurementError,"RTC_INCOMPLETE"):
            v.final(settled())
        v.emit(dict(type="DONE"))
        self.assertEqual(v.final(settled()),"new goal")
        self.assertNotIn('earliest',str(v.snapshot()))
        self.assertNotIn('new goal',str(v.snapshot()))
        v.release()
        self.assertFalse(v.requests)
        self.assertIsNone(v.request)

    def test_no_early_fallback_and_late_race(self):
        for early_offer in (False,True):
            v = steer.Voice()
            v.emit(dict(type="RTC_AUDIO"))
            if early_offer:
                v.emit(dict(type="PANEL_PARTIAL",text="earliest"))
            v.emit(dict(type="SPEECH_END"))
            v.emit(dict(type="PANEL",text="definitive"))
            self.assertTrue(v.claim(0,timeout=0).final)

    def test_cancel_cannot_authorise(self):
        for cause in [dict(type="FAILED"), dict(type="PANEL_REJECTED",text="non_write")]:
            v=steer.Voice()
            v.emit(dict(type="RTC_AUDIO"))
            v.emit(dict(type="PANEL_PARTIAL",text="example"))
            v.emit(cause)
            with self.assertRaises(MeasurementError):
                v.require_live()

    def test_negative_measurements_are_not_zero(self):
        events=[dict(type=k,ms=100*i,ns=100000000*i,host_ns=100000000*i)
                for i,k in enumerate(["READY","PCM_RECEIVED","SPEECH_START","RTC_AUDIO",
                                      "PANEL_PARTIAL","SPEECH_END","RTC_AUDIO_END","PANEL_RECEIVED","PANEL","DONE"])]
        events[6].update(energy=True,delta=11,frames=10)
        v=dict(method="android_overlay",confidence="high",provisional=True,dispatch_ns=430000000,ms={"visible":-50})
        r=dict(events=events,prepare_ns=-100,speak_ns=50000000,versions=[v,dict(ms={"visible":900})],draft=True,clock_error_ms=10,
               opening=dict(request_ns=405000000))
        early.acceleration(r)
        self.assertEqual(r["speed"]["first_after_start_ms"],250)
        self.assertTrue(r["speed"]["pre_end_frame"])
        v['method']='arrival_upper_bound'
        early.acceleration(r)
        self.assertFalse(r["speed"]["pre_end_frame"])



    def test_all_supplements_in_order_before_end(self):
        v=steer.Voice()
        v.emit(dict(type="RTC_AUDIO"))
        v.emit(dict(type="PANEL_PARTIAL",text="primary"))
        first=v.claim(0,timeout=0)
        for text in ("additional", "more detail"):
            v.emit(dict(type="PANEL_PARTIAL",text=text))
        self.assertFalse(v.current(first))
        second=v.claim(1,timeout=0)
        self.assertEqual(second.requests[1:],("additional","more detail"))
        v.emit(dict(type="SPEECH_END"))
        self.assertFalse(v.current(second))
        v.emit(dict(type="PANEL",text="corrected"))
        v.emit(dict(type="DONE"))
        self.assertEqual(v.final(settled()),"corrected")

    def test_draft_cannot_replace_final_command(self):
        v=steer.Voice()
        for item in ("RTC_AUDIO","PANEL_PARTIAL","SPEECH_END","PANEL","DONE"):
            v.emit(dict(type=item,text="取消" if item=="PANEL" else "start"))
        with self.assertRaisesRegex(MeasurementError,"DRAFT_WITHDRAWN"):
            v.final(settled())

    def test_change_or_withdrawal(self):
        for command in ('取消。','撤回刚才这个','算了，不要做了','Cancel!'):
            v=steer.Voice()
            v.emit(dict(type="RTC_AUDIO"))
            v.emit(dict(type="PANEL_PARTIAL",text=command))
            with self.assertRaises(MeasurementError):
                v.claim(0,timeout=0)
        v=steer.Voice()
        v.emit(dict(type="RTC_AUDIO"))
        for offer in ('清单','清单，加标题'):
            v.emit(dict(type="PANEL_PARTIAL",text=offer))
        self.assertEqual(v.claim(0,timeout=0).requests,("清单","清单，加标题"))
        self.assertFalse(early.withdrawn("取消按钮换红色"))
