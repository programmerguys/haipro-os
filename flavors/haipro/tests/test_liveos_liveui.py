# SPDX-License-Identifier: Apache-2.0
"""On-device self-evolve: `haipro live liveui` (flavors/haipro/liveos/cli/liveui.py) against a fake adb that plays the
phone's root `app_process` client: explicit wireless serials only, the one-shot deploy (broker check, both kits for
the hotpush base, push, hotpatch/kit/install, hotpatch/enable, liveui/kit/install), and the edit commands."""

from __future__ import annotations

import base64
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HAIPRO))
from liveos.cli import _adb, hotpatch, liveui  # noqa: E402

CLIENT = re.compile(r"app_process /system/bin 'org\.agentos\.lab\.LivePolicyActions\$Client' (\S+)")


class Phone:
    """adb + the broker behind the root client. ``answers`` maps an action to a result dict, a BrokerError code
    string (refusal), or a callable(request) returning either."""

    def __init__(self, answers):
        self.answers = answers
        self.requests = []
        self.pushed = {}
        self.removed = []
        self.node = []
        self.calls = []

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        if cmd[0] == "node":
            self.node.append(cmd)
            out = pathlib.Path(cmd[cmd.index("--zip") + 1])
            out.write_bytes(b"PK-" + pathlib.Path(cmd[1]).name.encode())
            return subprocess.CompletedProcess(cmd, 0, json.dumps({"ok": True, "baseBuildId": cmd[cmd.index("--build-id") + 1]}) + "\n", "")
        if "push" in cmd:
            self.pushed[cmd[-1]] = pathlib.Path(cmd[-2]).read_bytes()
            return subprocess.CompletedProcess(cmd, 0, "1 file pushed\n", "")
        if cmd[-3:-1] == ["shell", "rm"] or cmd[-4:-2] == ["shell", "rm"]:
            self.removed.append(cmd[-1])
            return subprocess.CompletedProcess(cmd, 0, "", "")
        if cmd[-2] == "shell" and cmd[-1].startswith(_adb.ROOT_SH_C):
            script = cmd[-1][len(_adb.ROOT_SH_C):].strip("'").replace("'\"'\"'", "'")
            if "pgrep -f org.agentos.lab.TaskBroker" in script:
                return subprocess.CompletedProcess(cmd, 0, "/system_ext/framework/agentos-task-broker.jar\n", "")
            m = CLIENT.search(script)
            if m:
                request = json.loads(base64.b64decode(m.group(1)))
                self.requests.append(request)
                answer = self.answers.get(request["action"], {})
                if callable(answer):
                    answer = answer(request)
                if isinstance(answer, str):
                    body = {"ok": False, "message": f"{answer}: refused"}
                else:
                    body = {"ok": True, "result": answer}
                return subprocess.CompletedProcess(cmd, 0, json.dumps(body) + "\n", "")
        return subprocess.CompletedProcess(cmd, 0, "", "")

    def actions(self):
        return [r["action"] for r in self.requests]


def run(argv, phone, cache=None):
    return liveui.run(argv, runner=phone, cache=cache or pathlib.Path(tempfile.mkdtemp()))


class SerialTest(unittest.TestCase):
    def test_serial_is_required_and_usb_is_refused_by_default(self):
        phone = Phone({})
        with self.assertRaisesRegex(ValueError, "--serial is required"):
            run(["status"], phone)
        with self.assertRaisesRegex(ValueError, "looks like a USB device"):
            run(["status", "--serial", "46170DLAQ0006D"], phone)
        self.assertEqual(phone.calls, [], "nothing ran on any device")
        for wireless in ("192.168.1.10:5555", "adb-46170DLAQ0006D-AbCdEf._adb-tls-connect._tcp", "localhost:15555", "[fe80::1]:5555"):
            self.assertEqual(liveui.check_serial(wireless, False), wireless)
        self.assertEqual(liveui.check_serial("46170DLAQ0006D", True), "46170DLAQ0006D")

    def test_env_serial_is_ignored(self):
        phone = Phone({})
        with self.assertRaisesRegex(ValueError, "--serial is required"):
            liveui.run(["status"], runner=phone, env={"HAIPRO_SERIAL": "192.168.1.10:5555", "ANDROID_SERIAL": "x"})


class DeployTest(unittest.TestCase):
    def setUp(self):
        self.cache = pathlib.Path(tempfile.mkdtemp())
        work = self.cache / "192.168.1.10_5555"
        (work / "base-build").mkdir(parents=True)
        (work / "state.json").write_text(json.dumps({"baseBuildId": "live-c15d0827-x", "lastBuildId": "live-c15d0827-y"}))

    def test_deploy_builds_both_kits_for_the_hotpush_base_and_installs_them_in_order(self):
        statuses = iter([{"ready": False, "problems": ["LIVE_UI_NO_KIT"]}, {"ready": True, "problems": []}])
        phone = Phone({
            "liveui/status": lambda r: next(statuses),
            "hotpatch/kit/install": {"baseBuildId": "live-c15d0827-x", "modules": 371},
            "hotpatch/enable": {"keyId": "ed25519:0123456789abcdef", "appRestartNeeded": True},
            "liveui/kit/install": {"baseBuildId": "live-c15d0827-x", "files": 27, "workspaceReset": True},
        })
        result = run(["deploy", "--serial", "192.168.1.10:5555"], phone, self.cache)
        self.assertTrue(result["ready"])
        self.assertTrue(result["appRestartNeeded"])
        self.assertEqual(result["baseBuildId"], "live-c15d0827-x")
        self.assertEqual(phone.actions(), ["liveui/status", "hotpatch/kit/install", "hotpatch/enable", "liveui/kit/install", "liveui/status"])
        scripts = [pathlib.Path(c[1]).name for c in phone.node]
        self.assertEqual(scripts, ["build-evolve-kit.cjs", "build-liveui-kit.cjs"])
        for cmd in phone.node:
            self.assertEqual(cmd[cmd.index("--build-id") + 1], "live-c15d0827-x")
            self.assertEqual(pathlib.Path(cmd[cmd.index("--base") + 1]), (self.cache / "192.168.1.10_5555" / "base-build").resolve())
        installs = [r["path"] for r in phone.requests if r["action"].endswith("kit/install")]
        self.assertEqual(sorted(installs), sorted(phone.pushed), "each install reads the file just pushed")
        self.assertTrue(all(p.startswith("/data/local/tmp/haipro-") for p in installs))
        self.assertEqual(sorted(phone.removed), sorted(installs), "staged copies removed")
        for cmd in phone.calls:
            if cmd[0] == "adb":
                self.assertEqual(cmd[1:3], ["-s", "192.168.1.10:5555"], "every adb call names the serial")

    def test_deploy_stops_before_building_when_the_broker_has_no_liveui(self):
        phone = Phone({"liveui/status": "HAIPRO_ACTION_INVALID"})
        with self.assertRaises(hotpatch.BrokerError) as caught:
            run(["deploy", "--serial", "192.168.1.10:5555"], phone, self.cache)
        self.assertEqual(caught.exception.code, "LIVE_UI_BROKER_MISSING")
        self.assertEqual(phone.node, [])
        self.assertEqual(phone.pushed, {})

    def test_deploy_needs_a_base(self):
        phone = Phone({"liveui/status": {"ready": False}})
        with self.assertRaisesRegex(ValueError, "no hotpush base"):
            run(["deploy", "--serial", "10.0.0.2:5555"], phone, self.cache)
        with self.assertRaisesRegex(ValueError, "go together"):
            run(["deploy", "--serial", "10.0.0.2:5555", "--base", "/x"], phone, self.cache)

    def test_explicit_base_and_esbuild_and_skip_enable(self):
        base = pathlib.Path(tempfile.mkdtemp()) / "base"
        base.mkdir()
        phone = Phone({"liveui/status": {"ready": True}})
        run(["deploy", "--serial", "10.0.0.2:5555", "--base", str(base), "--build-id", "b-1", "--esbuild", "/opt/esbuild", "--skip-enable"], phone)
        self.assertNotIn("hotpatch/enable", phone.actions())
        liveui_cmd = [c for c in phone.node if c[1].endswith("build-liveui-kit.cjs")][0]
        self.assertEqual(liveui_cmd[liveui_cmd.index("--esbuild") + 1], "/opt/esbuild")


class EditCommandsTest(unittest.TestCase):
    def test_checked_apply_and_legacy_broker(self):
        digest = "a1" * 32
        serial = ["--serial", "192.168.1.10:5555"]
        def apply(request):
            return {"outcome": "checked", "planDigest": digest} if request["dryRun"] else {"outcome": "committed"}

        phone = Phone({"liveui/status": {"applyPlanSchema": "haipro.liveui-plan/1"}, "liveui/apply": apply})
        plan = run(["apply", "--dry-run", "--force", *serial], phone)
        guarded = ["apply", "--expected-plan-digest", plan["planDigest"], "--force", *serial]
        self.assertEqual(run(guarded, phone)["outcome"], "committed")
        self.assertEqual(phone.actions(), ["liveui/apply", "liveui/status", "liveui/apply"])
        self.assertNotIn("expectedPlanDigest", phone.requests[0])
        self.assertEqual(phone.requests[-1]["expectedPlanDigest"], digest)
        self.assertTrue(phone.requests[-1]["force"])
        self.assertFalse(phone.requests[-1]["dryRun"])
        legacy = Phone({"liveui/status": {"ready": True}})
        with self.assertRaisesRegex(ValueError, "LIVE_UI_PLAN_UNSUPPORTED"):
            run(guarded, legacy)
        self.assertEqual(legacy.actions(), ["liveui/status"])
        for bad in ("", digest.upper(), "1" * 63):
            with self.assertRaisesRegex(ValueError, "64 lowercase"):
                run(["apply", "--expected-plan-digest", bad, *serial], legacy)
        self.assertEqual(legacy.actions(), ["liveui/status"])

    def test_write_apply_revert_read(self):
        phone = Phone({
            "liveui/write": lambda r: {"path": r["path"], "size": len(r["content"])},
            "liveui/apply": {"outcome": "committed", "firstFrameMs": 280.5},
            "liveui/revert": {"outcome": "committed"},
            "liveui/read": {"path": "src/livehome/LiveHomeRoot.tsx", "content": "export {};\n"},
        })
        src = pathlib.Path(tempfile.mkdtemp()) / "Root.tsx"
        src.write_text("export const x = 1;\n", encoding="utf-8")
        serial = ["--serial", "192.168.1.10:5555"]
        self.assertEqual(run(["write", "src/livehome/LiveHomeRoot.tsx", str(src), *serial], phone)["size"], 20)
        self.assertEqual(run(["apply", "--wait-ms", "4000", "--note", "orange", *serial], phone)["outcome"], "committed")
        run(["revert", "src/livehome/LiveHomeRoot.tsx", *serial], phone)
        run(["revert", *serial], phone)
        out = pathlib.Path(tempfile.mkdtemp()) / "out.tsx"
        result = run(["read", "src/livehome/LiveHomeRoot.tsx", "--out", str(out), *serial], phone)
        self.assertNotIn("content", result)
        self.assertEqual(out.read_text(encoding="utf-8"), "export {};\n")
        apply = [r for r in phone.requests if r["action"] == "liveui/apply"][0]
        self.assertEqual((apply["waitMs"], apply["note"], apply["dryRun"]), (4000, "orange", False))
        reverts = [r for r in phone.requests if r["action"] == "liveui/revert"]
        self.assertEqual(reverts[0]["paths"], ["src/livehome/LiveHomeRoot.tsx"])
        self.assertNotIn("paths", reverts[1], "no paths = revert everything")

    def test_history_undo_checkout_tag_export(self):
        fork = {"schema": "haipro.liveui-fork/1", "revId": "r2", "files": [{"path": "src/livehome/liveHomeTheme.ts", "content": "x"}]}
        phone = Phone({
            "liveui/history": {"head": "r2", "revisions": []},
            "liveui/undo": {"outcome": "committed", "head": "r1"},
            "liveui/checkout": {"outcome": "committed", "head": "r2"},
            "liveui/tag": lambda r: {"tag": r["name"], "revId": r.get("revId", "r2")},
            "liveui/export": fork,
            "liveui/apply": {"outcome": "committed", "revId": "r3"},
        })
        serial = ["--serial", "192.168.1.10:5555"]
        self.assertEqual(run(["apply", "--summary", "极简黑金", *serial], phone)["revId"], "r3")
        self.assertEqual(run(["history", "--limit", "5", *serial], phone)["head"], "r2")
        self.assertEqual(run(["undo", "--steps", "2", *serial], phone)["head"], "r1")
        self.assertEqual(run(["checkout", "极简黑金", "--rebase", *serial], phone)["head"], "r2")
        self.assertEqual(run(["tag", "noir-clock", "--rev", "r1", *serial], phone)["revId"], "r1")
        run(["tag", "noir-clock", "--delete", *serial], phone)
        out = pathlib.Path(tempfile.mkdtemp()) / "fork.json"
        summary = run(["export", "r2", "--out", str(out), *serial], phone)
        self.assertEqual((summary["revId"], summary["files"]), ("r2", 1))
        self.assertEqual(json.loads(out.read_text(encoding="utf-8"))["schema"], "haipro.liveui-fork/1")
        run(["export", "--no-content", *serial], phone)
        by = {}
        for r in phone.requests:
            by.setdefault(r["action"], []).append(r)
        self.assertEqual(by["liveui/apply"][0]["summary"], "极简黑金")
        self.assertEqual(by["liveui/history"][0]["limit"], 5)
        self.assertEqual(by["liveui/undo"][0]["steps"], 2)
        self.assertEqual((by["liveui/checkout"][0]["revId"], by["liveui/checkout"][0]["rebase"]), ("极简黑金", True))
        tag = by["liveui/tag"][0]
        self.assertEqual((tag["name"], tag["revId"], tag["delete"]), ("noir-clock", "r1", False))
        self.assertTrue(by["liveui/tag"][1]["delete"])
        self.assertEqual(by["liveui/export"][1]["content"], False)

    def test_broker_refusal_keeps_its_code(self):
        phone = Phone({"liveui/write": "LIVE_UI_PATH_OUTSIDE"})  # e.g. modules/… (outside src/)
        src = pathlib.Path(tempfile.mkdtemp()) / "x.ts"
        src.write_text("x", encoding="utf-8")
        with self.assertRaises(hotpatch.BrokerError) as caught:
            run(["write", "modules/taku-agent/index.ts", str(src), "--serial", "192.168.1.10:5555"], phone)
        self.assertEqual(caught.exception.code, "LIVE_UI_PATH_OUTSIDE")


if __name__ == "__main__":
    unittest.main()
