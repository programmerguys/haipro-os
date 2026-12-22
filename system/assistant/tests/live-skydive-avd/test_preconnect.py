"""Wire-level preconnection tests. Fake socket only; never contact adb or the service."""
import io
import json
import struct
import sys
import unittest
from unittest.mock import MagicMock, patch

import bridge


PNG = b"fixture screen"
PCM = b"voice data"
PRE = ("CONNECTING", "SESSION_CREATED", "CONNECTED", "READY")
POST = ("PCM_RECEIVED", "SPEECH_START", "RTC_AUDIO", "SPEECH_END", "AUDIO_END",
        "RTC_AUDIO_END", "PANEL_RECEIVED", "PANEL", "DONE")


class Preconnect(unittest.TestCase):
    def setUp(self):
        self.live = MagicMock()
        offline = patch.dict(sys.modules, {"liveui": self.live})
        offline.start()
        self.addCleanup(offline.stop)
        fake = patch.object(bridge.socket, "create_connection")
        self.connect = fake.start()
        self.addCleanup(fake.stop)
        self.sky = bridge.Bridge(1)
        self.sky.single = MagicMock()
        self.stream = self.sky.run(PCM)
        self.seen = []

    def wire(self, order=PRE + POST):
        self.sock = self.connect.return_value.__enter__.return_value
        def event(name):
            text = ("baseline=4 first=6 total=29 delta=25 energy=true frames=15"
                    if name == "RTC_AUDIO_END" else "")
            return (json.dumps(dict(type=name, text=text)) + "\n").encode()
        self.sock.makefile.return_value = io.BytesIO(b"".join(map(event, order)))

    def emit(self, event):
        self.seen.append(event["type"])

    def test_no_pcm_until_call(self):
        self.wire()
        self.stream.prepare(PNG, self.emit)
        self.assertEqual(self.seen, list(PRE))
        self.sock.sendall.assert_called_once()
        header = self.sock.sendall.call_args.args[0]
        size = struct.unpack(">I", header[:4])[0]
        self.assertEqual(json.loads(header[4:4+size]), dict(op="prepare", png=len(PNG), pcm=0))
        self.assertEqual(header[4+size:], PNG)
        self.stream(PNG, self.emit)
        self.assertEqual(self.seen, list(PRE + POST))
        self.connect.assert_called_once()
        self.assertEqual(self.sock.sendall.call_count, 2)
        self.sock.sendall.assert_called_with(struct.pack(">I", len(PCM)) + PCM)
        self.stream.close()
        self.sky.single.assert_not_called()

    def test_direct_and_repeat_are_independent(self):
        for i in range(2):
            self.wire()
            self.stream(PNG, self.emit)
            self.assertEqual(self.connect.call_count, i + 1)
        self.assertEqual(self.seen, list(PRE + POST) * 2)

    def test_cancel_only_held_connection(self):
        self.wire()
        self.stream.prepare(PNG, self.emit)
        self.stream.close()
        self.stream.close()
        with self.assertRaises(RuntimeError):
            self.stream(PNG, self.emit)
        self.sky.single.assert_called_once_with("stop")
        self.sock.sendall.assert_called_once()
        self.assertTrue(self.sock.makefile.return_value.closed)

    def test_cancel_during_target_check_never_opens_socket(self):
        self.live._target.side_effect = self.stream.close
        with self.assertRaisesRegex(RuntimeError, "Cancelled"):
            self.stream.prepare(PNG, self.emit)
        self.connect.assert_not_called()

    def test_finish_waits_for_cancelled_session_cleanup(self):
        self.wire()
        self.stream.prepare(PNG, self.emit)
        self.sky.single.side_effect = [None, RuntimeError("IllegalStateException"), "closed"]
        with patch.object(bridge.time, "sleep"):
            self.assertEqual(self.sky.finish(), "closed")
        self.assertEqual([c.args[0] for c in self.sky.single.call_args_list], ["stop", "finish", "finish"])
        self.assertTrue(self.sock.makefile.return_value.closed)
        self.sock.sendall.assert_called_once()

    def test_other_caller_cannot_consume_ready_session(self):
        self.wire()
        self.stream.prepare(PNG, self.emit)
        with self.assertRaises(RuntimeError):
            self.sky.run(PCM).prepare(PNG, self.emit)
        self.stream(PNG, self.emit)
        self.connect.assert_called_once()

    def test_mismatched_screen_and_expiry_are_terminal(self):
        for stale in (True, False):
            self.wire()
            stream = self.sky.run(PCM)
            stream.prepare(PNG, self.emit)
            with patch.object(bridge.time, "monotonic", return_value=stream.expires if stale else 0):
                with self.assertRaisesRegex(RuntimeError, "Stale"):
                    stream(PNG if stale else b"changed", self.emit)
            stream.close()
            self.assertTrue(self.sock.makefile.return_value.closed)
        self.assertEqual(self.sock.sendall.call_count, 2)
        self.assertEqual(self.sky.single.call_count, 2)

    def test_lost_media_and_premature_panel_fail(self):
        for order in (PRE[1:], PRE[:2] + ("READY",), PRE + ("SPEECH_START",),
                      PRE + ("PANEL",), PRE + POST[:-1], PRE + POST[:4] + ("PANEL_RECEIVED", "PANEL"),
                      PRE + POST[:-1] + ("PANEL",), PRE + ("CANCELLED",)):
            with self.subTest(order=order):
                self.wire(order)
                with self.assertRaises(RuntimeError):
                    self.sky.run(PCM)(PNG, self.emit)
                self.assertTrue(self.sock.makefile.return_value.closed)

    def test_acknowledgement_is_accepted_before_video_poll_but_panel_is_held(self):
        self.wire(PRE + POST[:5] + ("PANEL_RECEIVED", "RTC_AUDIO_END", "PANEL", "DONE"))
        self.stream(PNG, self.emit)
        self.assertEqual(self.seen[-3:], ["RTC_AUDIO_END", "PANEL", "DONE"])

    def test_callback_raises_before_audio(self):
        self.wire()
        def reject(e):
            if e["type"] == "READY":
                raise ValueError("host abort")
        with self.assertRaisesRegex(ValueError, "host abort"):
            self.stream.prepare(PNG, reject)
        self.sock.sendall.assert_called_once()
        self.assertTrue(self.sock.makefile.return_value.closed)
        self.sky.single.assert_called_once_with("stop")


if __name__ == "__main__":
    unittest.main()
