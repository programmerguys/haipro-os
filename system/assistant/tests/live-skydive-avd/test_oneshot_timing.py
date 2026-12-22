import json
import subprocess
import unittest
from unittest.mock import patch

import oneshot_timing


# Large monotonic ticks exercise subtraction before float conversion.
BASE = 10**17
MS = 1_000_000


class OneShotTimingTests(unittest.TestCase):
    def setUp(self):
        self.events = dict(start_ns=BASE, request_ns=BASE+12*MS, first_code_ns=BASE+123*MS,
                           completion_ns=BASE+590*MS, check_ns=BASE+610*MS)
        self.stage = dict(dir="01", dispatch_ns=BASE+611*MS, confirmed_ns=BASE+800*MS,
                          capture_end_ns=BASE+840*MS)
        self.match = dict(visible_ns=BASE+784*MS+123_000, frame_index=17,
                          method="android_overlay", upper_bound=False, confidence="high")
        mock = patch.object(oneshot_timing.stage_frames, "analyse")
        self.addCleanup(mock.stop)
        self.analyse = mock.start()
        self.analyse.return_value = dict(stages=[self.match], blank_frames=2, clock_error_ms=1.25)

    def record(self):
        result = oneshot_timing.measure("offline", self.stage, self.events)
        self.assertEqual(json.loads(json.dumps(result, allow_nan=False)), result)
        return result

    def test_painted_frame_can_precede_confirmation(self):
        result = self.record()
        self.analyse.assert_called_once_with("offline", [self.stage])
        self.assertEqual(result, dict(model_ms=578.0, generate_ms=590.0, first_token_ms=123.0,
                                      check_ms=20.0, after_check_ms=174.123, first_ms=784.123,
                                      first_upper_ms=None, method="android_overlay", confidence="high",
                                      frame_index=17, upper_bound=False, clock_error_ms=1.25,
                                      blank_frames=2, reason="matched"))

    def test_arrival_is_never_reported_as_exact(self):
        self.match.update(method="arrival_upper_bound")
        result = self.record()
        self.assertIs(result["upper_bound"], True)
        self.assertEqual(result["first_ms"], result["first_upper_ms"])
        self.assertEqual(result["frame_index"], 17)

    def test_screenshot_does_not_supply_an_unobserved_frame(self):
        self.match.update(method="screencap_upper_bound", visible_ns=self.stage["capture_end_ns"],
                          frame_index=None, confidence="medium")
        result = self.record()
        self.assertEqual(result["first_upper_ms"], 840)
        self.assertIs(result["upper_bound"], True)
        self.assertIsNone(result["first_ms"])
        self.assertIsNone(result["after_check_ms"])
        self.assertIsNone(result["frame_index"])

    def test_no_visual_match_keeps_model_cost(self):
        self.match.update(method="unresolved", visible_ns=None, reason="empty_reference")
        result = self.record()
        self.assertEqual(result["model_ms"], 578)
        self.assertEqual(result["reason"], "empty_reference")
        self.assertEqual(result["blank_frames"], 2)
        self.assertIsNone(result["first_ms"])
        self.assertIsNone(result["after_check_ms"])
        self.assertIsNone(result["upper_bound"])

    def test_missing_or_corrupt_capture(self):
        for error in (FileNotFoundError("private path"), subprocess.CalledProcessError(1, "tool")):
            self.analyse.side_effect = error
            result = self.record()
            self.assertEqual(result["reason"], "analysis_failed")
            self.assertEqual(result["generate_ms"], 590)
            self.assertIsNone(result["first_ms"])
            self.assertIsNone(result["blank_frames"])
            self.assertNotIn("private", json.dumps(result))

    def test_no_dispatch_no_decoding(self):
        self.stage = None
        self.events.pop("first_code_ns")
        self.events.pop("check_ns")
        result = self.record()
        self.analyse.assert_not_called()
        self.assertEqual(result["model_ms"], 578)
        self.assertIsNone(result["check_ms"])
        self.assertIsNone(result["first_token_ms"])
        self.assertIsNone(result["first_ms"])

    def test_impossible_timing_or_absent_evidence_cannot_count(self):
        for patch_fields in ({"before_hot": True}, {"visible_ns": BASE}, {"frame_index": None}):
            with self.subTest(patch_fields):
                with patch.dict(self.match, patch_fields):
                    result = self.record()
                    self.assertIsNone(result["first_ms"])
                    self.assertIsNone(result["after_check_ms"])
                    self.assertEqual(result["model_ms"], 578)

    def test_order_and_zero(self):
        self.events.update(first_code_ns=BASE+591*MS, check_ns=BASE+590*MS)
        result = self.record()
        self.assertIsNone(result["first_token_ms"])
        self.assertEqual(result["check_ms"], 0)
        self.events.update(check_ns=BASE+620*MS)
        self.assertEqual(self.record()["reason"], "invalid_window")
