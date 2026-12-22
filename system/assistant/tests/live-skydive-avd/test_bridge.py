"""Offline guards. These do not represent an authenticated voice session."""
import unittest
from unittest.mock import patch
import bridge
import measure
import readability


class Routing(unittest.TestCase):
    def test_wrong_source_never_satisfies_request(self):
        for local, wrong in [(False, "LOCAL_PARSE"), (True, "PANEL")]:
            voice = measure._Voice(local)
            voice.emit(dict(type=wrong, text="not this route"))
            self.assertIsNone(voice.request)
            self.assertNotIn("not this route", str(voice.events))

    def test_failed_capture_does_not_pass(self):
        c = bridge.Bridge(1)
        for kind in ("DONE", "CANCELLED", "PANEL_RECEIVED"):
            with patch.object(c, "events", return_value=[dict(type=kind)]), patch("liveui._target"):
                with self.assertRaises(RuntimeError):
                    c.run(b"")(b"", lambda event: None)

    def test_voice_stats_and_clock(self):
        voice = measure._Voice(False)
        for t, kind in enumerate(("CONNECTING", "CONNECTED", "READY", "SPEECH_START", "SPEECH_END",
                                  "RTC_AUDIO_END", "PANEL_RECEIVED", "PANEL", "DONE")):
            detail = "baseline=8 first=9 total=95 delta=87 energy=true frames=21" if kind=="RTC_AUDIO_END" else "synthetic"
            voice.emit(dict(type=kind, ms=t*10, ns=t*10000000, text=detail))
        self.assertEqual(voice.take(), "synthetic")
        self.assertEqual(voice.events[5]["delta"], 87)
        self.assertNotIn("synthetic", str(voice.events))
        sync = dict(offset_ns=1_000_000, error_ns=10)
        record = dict(path="skydive-webrtc", events=voice.events, host=dict(edit_ns=90_000_000),
                      frames=dict(visible_ns=100_000_000), committed=True)
        times = measure._timings(record, sync, sync)
        self.assertEqual(times["connect"], 10)
        self.assertEqual(times["speech_end_to_panel_received"], 20)
        self.assertEqual(times["speech_end_to_visible"], 61)
        self.assertIsNone(times["local_asr"])

    def test_no_duplicate_request(self):
        voice = measure._Voice(False)
        voice.emit(dict(type="SPEECH_END"))
        for i in range(2):
            voice.emit(dict(type="PANEL", text="example"))
        with self.assertRaisesRegex(measure.MeasurementError,"MULTIPLE_PANELS"):
            voice.take()

    def test_literal_contrast(self):
        old = '<Metric value={n} />'
        new = '<Metric value={n} color="#323232" />'
        self.assertIsNone(readability.review(old,'#323232','#171719')(new))
        self.assertIsNone(readability.review(old,'change','#171719')(old))
        self.assertIsNotNone(readability.review(old,'change','#171719')(new))
        for mid, bg in [('#777777', '#FFFFFF'), ('#0000FF','#171719'), ('#243525','#151515')]:
            alt=readability.tint(mid,bg)
            self.assertGreaterEqual(readability._contrast(readability._rgb(alt),readability._rgb(bg)),4.5)

    def test_counter_times(self):
        r = dict(path="zipformer-parser", committed=True, events=[
            dict(type="SPEECH_END", local_ns=1000000),
            dict(type="ASR_FINAL", local_ns=2200000),
            dict(type="LOCAL_PARSE", host_ns=3000000)], host=dict(edit_ns=3100000),
            frames=dict(visible_ns=8000000))
        sync = dict(offset_ns=10000,error_ns=30)
        times = measure._timings(r,sync,sync)
        self.assertEqual(times["local_end_to_parser"],2)
        self.assertEqual(times["speech_end_to_visible"],7)
        self.assertIsNone(times["speech_end_to_panel_received"])
        r["committed"] = False
        self.assertIsNone(measure._timings(r,sync,sync)["speech_end_to_visible"])


if __name__ == "__main__":
    unittest.main()
