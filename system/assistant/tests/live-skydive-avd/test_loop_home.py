"""Offline contracts. All calls, frames, clock samples and device actions are stubs."""
from contextlib import nullcontext, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
import io
import json
import tempfile
import unittest
from unittest.mock import Mock, patch

import loop_home as home

MS = 1_000_000


class LoopHomeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.time = 10_000 * MS
        self.requests = []
        self.launches = []
        self.cases = []
        self.dispatch = None

    def sleep(self, seconds):
        self.time += round(seconds * home.SECOND)

    def run_plan(self, stops):
        testcase = self

        class Probe:
            def __init__(self, folder, max_seconds):
                self.logmarks = []
                self.sync1 = {"offset_ns": 101}
                self.sync2 = {"offset_ns": 103}

            def __enter__(self):
                return self

            def mark(self):
                return testcase.time

            def finish(self, receipt):
                self.logmarks.append({"build": receipt["buildId"], "wall_ns": testcase.dispatch + MS + 102,
                                      "recv_ns": testcase.time})

            def __exit__(self, *_):
                pass

        class Editor:
            def __init__(self, runtime, key):
                testcase.assertEqual(key, "offline")

            def loop_home(self, event, check, *, current, observe, channel):
                testcase.assertTrue(current())
                testcase.assertTrue(channel.prepare.called)
                case = event["answers"][0]["answer"]
                testcase.cases.append(case)
                stop, turns = stops[case]
                source = None
                for i in range(1, turns + 1):
                    start = testcase.time
                    request = start + 2 * MS
                    testcase.requests.append(request)
                    times = dict(start_ns=start, request_ns=request, first_code_ns=request+MS,
                                 completion_ns=start + 22*MS, check_ns=start + 25*MS, calls=1)
                    testcase.time = times["check_ns"]
                    success = (stop == "accepted" and i == turns) or (stop == "retained" and i == 1)
                    if success:
                        source = f"placeholder-{case}-{i}"
                        check(source, event, 100)
                    observe({"accepted": success}, times, f"stub-{i}\n", "" if success else "diagnostic")
                    times.clear()
                return SimpleNamespace(stop=stop, source=source)

        def verify(code, event, deadline):
            self.assertEqual(event, {"event": "desktop"})
            return {"ok": True}

        def publish(root, child, source, stage, base, previous):
            self.launches.append((source, base, previous))
            (root / stage["dir"] / "screen.png").write_bytes(b"reference")
            self.dispatch = self.time + MS
            stage.update(build=stage["dir"], dispatch_ns=self.dispatch,
                         confirmed_ns=self.time+15*MS, capture_end_ns=self.time+20*MS)
            self.sleep(.020)
            return {"buildId": stage["build"]}

        def analyse(folder, versions):
            stage = versions[0]
            self.assertEqual(stage["hot_ns"], self.dispatch + MS)
            self.assertTrue((folder / stage['dir'] / "screen.png").samefile(folder / "screen.png"))
            return {"stages": [{"method": "android_overlay", "visible_ns": self.dispatch + 8*MS,
                                "frame_index": 7, "confidence": "high"}], "clock_error_ms": 2, "blank_frames": 0}

        fake = SimpleNamespace(
            live=SimpleNamespace(DesktopReview=lambda _:verify, publish=publish),
            liveui=SimpleNamespace(source=lambda: "launcher"),
            replay=SimpleNamespace(server=lambda _:nullcontext(object()), frametime=SimpleNamespace(FrameProbe=Probe)),
        )
        clock = SimpleNamespace(monotonic_ns=lambda:self.time, monotonic=lambda:self.time/home.SECOND, sleep=self.sleep)
        with patch.object(home, 'j', fake), patch.object(home, 'time', clock), \
                patch.object(home.mdx_screen, 'MDXModel', Editor), \
                patch.object(home.ui_agent.provider, 'SpeechConnection', Mock), \
                patch.object(home.oneshot_timing.stage_frames, 'analyse', analyse), redirect_stdout(io.StringIO()):
            home.execute(self.root, [{"id": key, "request": key} for key in stops], 'offline', {"trials":[]})
        return json.loads((self.root / "summary.json").read_text())["trials"]

    def test_all_attempts_preserved_exactly_one_final_publish_each(self):
        a, b, c = self.run_plan({"alpha": ("accepted", 3), "beta": ("retained", 3), "gamma": ("rejected", 2)})
        self.assertEqual(self.cases, ["alpha", "beta", "gamma"])
        self.assertEqual(self.launches, [("placeholder-alpha-3", "launcher", None),
                                        ("placeholder-beta-1", "placeholder-alpha-3", {"buildId":"01"})])
        for test in (a, b, c):
            folder = self.root / test["dir"]
            self.assertEqual(test, json.loads((folder / "report.json").read_text()))
            for i, row in enumerate(test["rounds"], 1):
                self.assertEqual((folder / row["mdx"]).read_bytes(), f"stub-{i}\n".encode())
                self.assertEqual(row["times"]["calls"], 1)
                self.assertEqual(row["model_ms"], 20)
        for test, number in [(a, 3), (b, 1)]:
            self.assertEqual(test["published_round"], number)
            self.assertEqual((self.root / test["dir"] / "ready.mdx").read_text(), f"stub-{number}\n")
            timing = test["timing"]
            self.assertEqual(timing["model_ms"], 60)
            self.assertEqual(timing["first_ms"], 84)
            self.assertEqual(timing["first_from_request_ms"], 82)
            self.assertEqual(timing["first_token_ms"], 3)
            self.assertEqual(timing["after_check_ms"], 9)
        self.assertIsNone(c["timing"]["first_ms"])
        self.assertEqual(c["timing"]["model_ms"], 40)
        self.assertNotIn("stage", c)
        self.assertFalse((self.root / "03" / "ready.mdx").exists())
        for start in self.requests:
            self.assertLessEqual(sum(start <= t < start+60*home.SECOND for t in self.requests), 5)

    def test_two_short_cases_observe_40_second_start_spacing(self):
        self.run_plan({"one": ("accepted", 1), "two": ("accepted", 1)})
        self.assertEqual(self.requests[1]-self.requests[0], 40 * home.SECOND)

    def test_absolute_plan_required_and_original_bytes_preserved(self):
        p = self.root / "cases.json"
        raw = b'[{"id":"one","request":"offline"}]\r\n'
        p.write_bytes(raw)
        self.assertEqual(home.load_plan(p), (raw, json.loads(raw)))
        with self.assertRaises(ValueError):
            home.load_plan(Path('cases.json'))
        p.write_text('[{"id":"one","request":"a"},{"id":"one","request":"b"}]')
        with self.assertRaises(ValueError):
            home.load_plan(p)
