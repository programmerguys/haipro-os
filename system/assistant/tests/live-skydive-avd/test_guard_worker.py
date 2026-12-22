"""Offline tests of the real TypeScript guard and its private session worker."""
from concurrent.futures import ThreadPoolExecutor
import os
import signal
import time
import unittest

import early
import measure


GOOD = """import {Action} from '../livekit';
export default function Desktop(props: DesktopProps) {
  const save = () => props.saveData({count: 1});
  return <Action label="暂 停" onPress={save} />;
}"""
BAD = GOOD.replace("return <Action", "save(); return <Action")


class GuardWorker(unittest.TestCase):
    def test_matches_one_shot_and_handles_many_callers(self):
        sources = [GOOD, BAD, "export default", GOOD + "\n//" + "x" * 44000,
                   GOOD + "\r\n// 中文\n", GOOD.replace("暂 停", "🌱"),
                   GOOD + "\nfetch('SENSITIVE_EXAMPLE')"]
        expected = list(map(early.check, sources))
        self.assertFalse(expected[0])
        self.assertEqual(expected[1], "Draft check: EARLY_WRITE_OUTSIDE_EVENT")
        self.assertEqual(expected[-1], "Draft check: EARLY_EXTERNAL")
        with early.Guard() as worker, ThreadPoolExecutor(3) as pool:
            child = worker._child
            self.assertEqual(list(pool.map(worker, sources * 2)), expected * 2)
            self.assertEqual(worker.check("y" * 48001), "Draft check: EARLY_SOURCE")
            self.assertIs(child, worker._child)
        self.assertIsNotNone(child.poll())
        with self.assertRaisesRegex(measure.MeasurementError, "DRAFT_GUARD_UNAVAILABLE"):
            worker.check(GOOD)

    def test_rechecks_prepared_source(self):
        def checker(raw, context, deadline):
            return {"ok": True, "issue": "", "prepared": BAD}

        with early.Guard() as worker, ThreadPoolExecutor(1) as pool:
            pre = worker._sequence
            result = early.validate(GOOD, checker, pool, time.monotonic()+12, True,
                                    guard_worker=worker)
            self.assertFalse(result["ok"])
            self.assertIn("EARLY_WRITE_OUTSIDE_EVENT", result["issue"])
            self.assertEqual(worker._sequence, pre + 2)

    def test_crash_does_not_fall_back(self):
        with early.Guard() as worker:
            worker._child.kill()
            worker._child.wait()
            with self.assertRaisesRegex(measure.MeasurementError, "DRAFT_GUARD_UNAVAILABLE"):
                worker.check(GOOD)

    def test_timeout_kills_worker_and_invalidates_session(self):
        with early.Guard() as worker:
            child = worker._child
            os.kill(child.pid, signal.SIGSTOP)
            worker.timeout = 0.1
            with self.assertRaisesRegex(measure.MeasurementError, "DRAFT_GUARD_UNAVAILABLE"):
                worker.check(GOOD)
            self.assertIsNotNone(child.poll())
            with self.assertRaisesRegex(measure.MeasurementError, "DRAFT_GUARD_UNAVAILABLE"):
                worker.check(GOOD)
