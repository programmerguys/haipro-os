# SPDX-License-Identifier: Apache-2.0
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "taku-live" / "session-log.py"
NAME = "20261217-030405-s1.jsonl"
PRICING = {"currency": "CNY", "per_million_tokens": {"input_text": 1.5, "input_image": 1.5, "input_audio": 6, "output_text": 4.5, "output_audio": 12}}
START = {
    "type": "session_start", "at": "2026-12-17T03:04:05+08:00", "session_id": "s1", "backend": "QWEN", "model": "m", "prompt_version": "abcd1234",
    "tts_engine": "local", "tts_voice": "PHONE", "connect_ms": 400, "ready_ms": 700, "pricing": PRICING,
}
SUMMARY = {"type": "session_summary", "outcome": "COMPLETED", "reason": "", "duration_ms": 61000, "actions": 1}


def turn(number, **changes):
    tokens = {"input_text": 2000, "input_image": 600 * number, "input_audio": 10, "output_text": 20, "output_audio": 0}
    record = {f"{kind}_tokens": count for kind, count in tokens.items()}
    record |= {
        "type": "turn_record", "turn": number, "status": "completed", "total_tokens": sum(tokens.values()), "cached_tokens": None,
        "context_frames": number, "context_items": number * 3, "turn_cost": 0.004, "e2e_ms": number * 100, "response_done_ms": 500,
        "trigger": "tool_result", "tool_calls": [{"name": "tap", "arguments": {}}], "repairs": [], "direct_text": False, "interrupted": False,
        "results": [{"action": "click", "status": "ok", "reason": None, "ms": 60}],
    }
    return record | changes


def run(*lines, arguments=(), tail=""):
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder) / NAME
        path.write_text("".join(json.dumps(line, ensure_ascii=False) + "\n" for line in lines) + tail, encoding="utf-8")
        return subprocess.run([sys.executable, str(SCRIPT), str(path), *arguments], capture_output=True, text=True)


class SessionLogTest(unittest.TestCase):
    def row(self, output, label):
        return next(line for line in output.splitlines() if line.strip().startswith(label)).split()

    def test_costs_are_split_by_kind(self):
        output = run(START, turn(1), turn(2), SUMMARY).stdout
        self.assertEqual(self.row(output, "输入 文本"), ["输入", "文本", "4,000", "68.3%", "¥1.5", "¥0.0060", "66.7%"])
        self.assertEqual(self.row(output, "输入 图片")[2:], ["1,800", "30.7%", "¥1.5", "¥0.0027", "30.0%"])
        self.assertEqual(self.row(output, "合计"), ["合计", "5,860", "¥0.0090"])
        self.assertIn("第 1 轮 2,610（图片 600） → 第 2 轮 3,210（图片 1,200）", output)
        self.assertIn("最后一轮带着 2 张图、6 条历史", output)

    def test_speed_shows_percentiles(self):
        output = run(START, *(turn(number) for number in range(1, 21)), SUMMARY).stdout
        self.assertEqual(self.row(output, "端到端"), ["端到端", "1,000", "1,900", "2,000", "20"])
        self.assertEqual(self.row(output, "开口到出声"), ["开口到出声", "–", "–", "–", "0"])

    def test_violations_and_failures_are_counted_with_their_reasons(self):
        output = run(
            START,
            turn(1, direct_text=True, text="三点了", tool_calls=[]),
            turn(2, tool_calls=[{"name": "say", "arguments": {}}], results=[{"action": "say", "status": "refused", "reason": "缺少 text", "ms": None}]),
            turn(3, repairs=["pair_in_x"], results=[{"action": "click", "status": "failed", "reason": "too old", "ms": 1}]),
            turn(4, interrupted=True, interrupt_reason="sound_heard", status="cancelled"),
            {"type": "error", "kind": "connection", "message": "closed, 1007"},
            SUMMARY,
        ).stdout
        self.assertEqual(self.row(output, "违规直出文字")[1:], ["1", "/", "3", "33.3%"])
        self.assertEqual(self.row(output, "空 say")[2:], ["1", "/", "1", "100.0%"])
        self.assertEqual(self.row(output, "操作失败")[1:], ["1", "/", "3", "33.3%"])
        self.assertEqual(self.row(output, "断线"), ["断线", "1"])
        for detail in ("三点了", "say：缺少 text 1", "click：too old 1", "pair_in_x 1", "听到声音 1", "closed, 1007"):
            self.assertIn(detail, output)

    def test_what_the_phone_saw_itself_is_summed_up(self):
        output = run(
            START,
            turn(1, picture="full", outline_controls=10, frame_generation=3, outline_ms=40),
            turn(2, picture="small", outline_controls=20, outline_changes=2, frame_generation=5, outline_ms=4),
            turn(3, picture="none", outline_changes=0, frame_generation=5, interrupted=True, interrupt_reason="user_touched"),
            SUMMARY | {"late_actions": 2, "taken_over": 1},
        ).stdout
        self.assertEqual(self.row(output, "读控件"), ["读控件", "4", "40", "40", "2"])
        for line in (
            "发给模型的画面：清晰图 1，小图 1，未变化不发图 1",
            "附带控件清单：2 / 3 轮，平均 15 个控件。操作后对比 2 次，1 次有变化",
            "画面代际：3 → 5",
            "拦下的过期动作：2 次。用户动手接管：1 次",
            "用户动手接管 1",
        ):
            self.assertIn(line, output)

    def test_an_older_log_says_nothing_about_that(self):
        self.assertIn("这份日志没有记录", run(START, turn(1), SUMMARY).stdout)

    def test_a_backend_without_counts_is_not_shown_as_free(self):
        unknown = {f"{kind}_tokens": None for kind in ("input_text", "input_image", "input_audio", "output_text", "output_audio", "total")}
        output = run(START | {"pricing": None, "backend": "SKYDIVE"}, turn(1, trigger=None, **unknown), SUMMARY).stdout
        self.assertIn("无法估算费用", output)
        self.assertNotIn("¥", output)
        self.assertIn("触发来源：未知 1", output)

    def test_a_session_that_died_is_still_readable(self):
        done = run(START, turn(1), tail='{"type":"turn_rec')
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertIn("没有结尾", done.stdout)
        self.assertIn("有 1 行不完整", done.stdout)

    def test_anything_else_is_refused(self):
        done = run({"hello": 1})
        self.assertEqual(done.returncode, 1)
        self.assertNotIn("Traceback", done.stderr)

    def test_the_newest_log_is_read_from_the_chosen_phone(self):
        with tempfile.TemporaryDirectory() as folder:
            adb = Path(folder) / "adb"
            log = json.dumps(START) + "\n" + json.dumps(turn(1)) + "\n"
            adb.write_text(
                "#!/usr/bin/env python3\nimport os, sys\nopen(os.environ['TRACE'], 'a').write(' '.join(sys.argv[1:]) + '\\n')\n"
                f"print({NAME!r} + '\\n20261216-000000-s0.jsonl' if sys.argv[-1].endswith('logs') else {log!r})\n"
            )
            adb.chmod(0o755)
            trace = Path(folder) / "trace"
            environment = os.environ | {"ADB": str(adb), "TRACE": str(trace)}
            done = subprocess.run(
                [sys.executable, str(SCRIPT), "--serial", "phone:1", "--save", folder + "/kept"], capture_output=True, text=True, env=environment
            )
            self.assertEqual(done.returncode, 0, done.stderr)
            self.assertIn(NAME, done.stdout)
            self.assertTrue((Path(folder) / "kept" / NAME).is_file())
            calls = trace.read_text().splitlines()
            uri = "content://org.agentos.agent.home-assistant/taku-live-logs"
            self.assertEqual(calls, [f"-s phone:1 exec-out content read --uri {uri}", f"-s phone:1 exec-out content read --uri {uri}/{NAME}"])


if __name__ == "__main__":
    unittest.main()
