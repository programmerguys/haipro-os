"""Offline navigation wire tests. No account, hardware, model, or real speech is used."""
import io
import json
import struct
import sys
from unittest import TestCase
from unittest.mock import MagicMock, call, patch

import bridge


def png(w=1080, h=2424, tail=b""):
    # This is only a protocol header. The AVD additionally decodes the full PNG.
    return (b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" +
            struct.pack(">II", w,h) + bytes(9) + tail)


FIRST = b"\x05\x04"*12
FOLLOW = b"\x08\x09"*14
START = ("CONNECTING","CONNECTED","SESSION_CREATED","READY")
ONE = ("NAV_PCM_RECEIVED","NAV_SPEECH_START","NAV_RTC_AUDIO","NAV_SPEECH_END",
       "NAV_AUDIO_END",("NAV_RTC_AUDIO_END","baseline=3 first=4 total=9 delta=6 energy=true frames=7"))
TWO = ("PCM_RECEIVED","SPEECH_START","RTC_AUDIO","SPEECH_END","AUDIO_END",
       ("RTC_AUDIO_END","baseline=13 first=18 total=24 delta=11 energy=true frames=30"),
       "PANEL_RECEIVED",("PANEL","panel request"),"DONE")
OPEN = dict(kind="open",name="QA Only")
TAP = dict(kind="tap",x=901,y=622)


def nav(i, action):
    return ("NAV_ACTION",json.dumps(dict(id=i,**action)))


class NavigationTest(TestCase):
    def setUp(self):
        self.live = MagicMock()
        self.patch_obj(patch.dict(sys.modules, {"liveui": self.live}))
        self.connect = self.patch_obj(patch.object(bridge.socket,"create_connection"))
        self.sock = self.connect.return_value.__enter__.return_value
        self.sky = bridge.Bridge(1)
        self.sky.single = MagicMock()
        self.cb = MagicMock()
        self.seen = []

    def patch_obj(self,p):
        result = p.start()
        self.addCleanup(p.stop)
        return result

    def wire(self, events):
        rows = []
        for i,value in enumerate(events):
            kind, text = value if type(value) is tuple else (value,"")
            rows.append(json.dumps(dict(type=kind,text=text,ms=10*i,ns=10000*i))+"\n")
        self.sock.makefile.return_value = io.BytesIO("".join(rows).encode())
        self.sock.sendall.reset_mock()
        self.cb.reset_mock()
        self.seen.clear()

    def run_case(self,*actions,**kwargs):
        self.wire(START + ONE + actions + TWO)
        stream=self.sky.run(FIRST,navigate=self.cb,followup=FOLLOW,**kwargs)
        stream(png(),self.seen.append)

    def test_two_voices_approved_frames_and_receipts(self):
        self.cb.side_effect = [png(tail=b"x"),(png(tail=b"y"),True)]
        self.run_case(nav(1,OPEN),("NAV_FRAME","1"),nav(2,TAP),("NAV_DETAIL","2"))
        self.assertEqual(self.live._target.call_count,2)
        self.assertEqual(self.cb.call_args_list,[call(OPEN),call(TAP)])
        self.assertIsNone(self.sky._active)
        self.assertEqual(self.connect.call_count,1)
        self.assertEqual(self.seen[-2]["text"],"panel request")
        self.assertFalse(any("QA Only" in str(ev) for ev in self.seen))
        header,pcm,first,second=[c.args[0] for c in self.sock.sendall.call_args_list]
        self.assertEqual(json.loads(header[4:-len(png())]),
                         dict(op="prepare",png=len(png()),pcm=0,navigation=True))
        self.assertEqual(pcm,struct.pack(">I",len(FIRST))+FIRST)
        self.assertEqual(first,struct.pack(">III",1,len(png())+1,0)+png(tail=b"x"))
        self.assertEqual(second,struct.pack(">III",2,len(png())+1,len(FOLLOW))+png(tail=b"y")+FOLLOW)

    def test_ordinary_edit_rejects_navigation(self):
        self.wire(START+ONE+(nav(1,TAP),))
        with self.assertRaisesRegex(RuntimeError,"Navigation not enabled"):
            self.sky.run(FIRST)(png(),self.seen.append)
        self.cb.assert_not_called()

    def test_callback_denial_can_only_request_another_step(self):
        self.cb.side_effect=[None,(png(),True)]
        self.run_case(nav(1,TAP),("NAV_REJECTED","1"),nav(2,OPEN),("NAV_DETAIL","2"))
        self.assertEqual(self.sock.sendall.call_args_list[2].args[0],struct.pack(">III",1,0,0))

    def test_malformed_action_is_not_dispatched(self):
        for bad in (dict(kind="shell"),dict(kind="tap",x=-1,y=9),dict(kind="tap",x=True,y=9),
                    dict(kind="tap",x=1080,y=200),dict(kind="tap",x=2,y=2424),
                    dict(kind="open",name="untrusted\nextra"),dict(TAP,options="data")):
            with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                self.run_case(nav(1,bad))
            self.cb.assert_not_called()

    def test_stale_missing_and_duplicate_receipt(self):
        for items in ((), (nav(2,TAP),), (nav(1,TAP),), (nav(1,TAP),("NAV_FRAME","1")),
                      (nav(1,TAP),("NAV_DETAIL","2")),
                      (nav(1,TAP),("NAV_DETAIL","1"),nav(2,TAP)),
                      (nav(1,TAP),("NAV_DETAIL","1"),("NAV_DETAIL","1"))):
            self.cb.return_value=(png(),True)
            with self.subTest(items=items), self.assertRaises(RuntimeError):
                self.run_case(*items)
            self.assertLessEqual(self.cb.call_count,1)

    def test_geometry_and_image_validation(self):
        for bad in (b"opaque",png(1080,1920),png(w=0),png(h=20_000)):
            self.cb.return_value=bad
            with self.assertRaises((ValueError,RuntimeError)):
                self.run_case(nav(1,TAP))
            self.assertEqual(self.sock.sendall.call_count,2)

    def test_abort_callback_and_recheck_foreground(self):
        target=MagicMock(side_effect=[True,False])
        with self.assertRaisesRegex(RuntimeError,"Wrong navigation target"):
            self.run_case(nav(1,TAP),target_check=target)
        self.assertEqual(self.sock.sendall.call_count,1)
        self.cb.assert_not_called()
        self.cb.side_effect=RuntimeError("cancel")
        with self.assertRaisesRegex(RuntimeError,"cancel"):
            self.run_case(nav(1,TAP))
        self.assertEqual(self.sock.sendall.call_count,2)
        self.assertIsNone(self.sky._active)

    def test_independent_audio_required(self):
        order=START+ONE+(nav(1,TAP),("NAV_DETAIL","1"))+TWO
        for clip in (ONE[-1],TWO[-4]):
            for bad in ("baseline=1 first=2 total=3 delta=2 energy=false frames=20",
                        "baseline=12 first=15 total=13 delta=1 energy=true frames=12",
                        "baseline=13 first=18 total=20 delta=2 energy=true frames=22"):
                self.wire(tuple((clip[0],bad) if item==clip else item for item in order))
                self.cb.return_value=(png(),True)
                with self.assertRaises(RuntimeError):
                    self.sky.run(FIRST,navigate=self.cb,followup=FOLLOW)(png(),self.seen.append)
                self.assertFalse(any(e["type"]=="PANEL" for e in self.seen))

    def test_cannot_consume_followup_before_detail(self):
        self.wire(START+ONE+TWO)
        with self.assertRaisesRegex(RuntimeError,"navigation sequence"):
            self.sky.run(FIRST,navigate=self.cb,followup=FOLLOW)(png(),self.seen.append)
        self.cb.assert_not_called()
        self.assertFalse(any(e["type"]=="PANEL" for e in self.seen))

    def test_cancel_while_rechecking_target_does_not_release_pcm(self):
        target = MagicMock()
        stream = self.sky.run(FIRST, navigate=self.cb, followup=FOLLOW, target_check=target)
        self.wire(START+ONE)
        stream.prepare(png(),self.seen.append)
        target.side_effect = stream.close
        with self.assertRaisesRegex(RuntimeError,"Cancelled"):
            stream(png(),self.seen.append)
        self.sock.sendall.assert_called_once()
        self.cb.assert_not_called()
        self.sky.single.assert_called_once_with("stop")
