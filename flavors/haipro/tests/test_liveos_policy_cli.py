# SPDX-License-Identifier: Apache-2.0
"""PR A1: `haipro live policy` (flavors/haipro/liveos/cli/policy.py) on top of the pure-Java policy kernel.

Runs the real kernel through a real JDK 17 (skipped with a reason when none is installed)."""

from __future__ import annotations

import contextlib
import io
import json
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
from liveos.cli import policy  # noqa: E402

SPEC = REPO_ROOT / "spec" / "live-policy"
NEW = SPEC / "tables" / "home.minusone.ime-focus.json"
OLD = SPEC / "fixtures" / "home.minusone.ime-focus.pre143.json"
PORT = SPEC / "ports" / "home.minusone.ime-focus.json"
TRACE = SPEC / "fixtures" / "traces" / "ime-flash-142.trace.json"

try:
    policy.find_jdk()
    HAVE_JDK = True
except policy.ToolchainError:
    HAVE_JDK = False


def run(argv, root=REPO_ROOT):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        try:
            code = policy.main(argv, root=root)
        except SystemExit as exc:  # argparse
            code = exc.code
    return code, out.getvalue(), err.getvalue()


def run_json(argv):
    code, out, err = run(argv)
    return code, json.loads(out) if out.strip() else None, err


@unittest.skipUnless(HAVE_JDK, "needs a JDK 17 (JAVA_HOME or /opt/homebrew/opt/openjdk@17)")
class PolicyCliTest(unittest.TestCase):
    def test_lint_accepts_both_ime_focus_tables_and_the_port(self):
        code, data, err = run_json(["lint", str(NEW), str(OLD), str(PORT)])
        self.assertEqual(code, 0, err)
        self.assertTrue(data["ok"])
        kinds = [(r["kind"], r.get("rules")) for r in data["results"]]
        self.assertEqual(kinds, [("fsm", 16), ("fsm", 14), ("port", None)])

    def test_lint_refuses_malformed_files_with_their_codes(self):
        expected = json.loads((SPEC / "fixtures" / "malformed.expected.json").read_text(encoding="utf-8"))["expected"]
        names = ["25-id-mismatch.json", "36-unknown-op.json", "47-nine-ops-in-a-rule.json", "b1-invalid-byte-ff.bin",
                 "10-nesting-30000-brackets.json"]
        files = [str(SPEC / "fixtures" / "malformed" / n) for n in names]
        code, data, _ = run_json(["lint", "--port", str(PORT), *files])
        self.assertEqual(code, 1)
        self.assertFalse(data["ok"])
        self.assertEqual([r["code"] for r in data["results"]], [expected[n] for n in names])

    def test_lint_resolves_the_port_from_the_table(self):
        code, data, _ = run_json(["lint", str(SPEC / "fixtures" / "malformed" / "27-port-abi-2.json")])
        self.assertEqual(code, 1)
        self.assertEqual(data["results"][0]["code"], "POLICY_PORT_ABI")

    def test_replay_of_the_142_trace_shows_the_flash_only_under_the_old_table(self):
        code, report, err = run_json(["replay", "--trace", str(TRACE), "--recorded", str(OLD), "--candidate", str(NEW)])
        self.assertEqual(code, 0, err)
        self.assertTrue(report["consistent"])
        self.assertEqual(report["firstDivergence"], 4)
        step = report["diverged"][0]
        self.assertEqual((step["event"], step["arg"]), ("hostWindowFocus", 0))
        self.assertEqual(step["recorded"]["ops"], ["revokeEmbeddedFocus", "hideIme", "reportImeShown:0"])
        self.assertEqual(step["candidate"]["ops"], [])
        self.assertEqual(step["candidate"]["after"], "REQUESTED")
        self.assertEqual(report["final"], {"recorded": "IDLE", "candidate": "IDLE"})

    def test_replay_accepts_the_spec_command_line_with_an_explicit_port(self):
        code, report, _ = run_json(["replay", "--port", str(PORT), "--trace", str(TRACE), "--recorded", str(OLD), "--candidate", str(OLD)])
        self.assertEqual(code, 0)
        self.assertEqual(report["diverged"], [])

    def test_diff_names_the_143_fix(self):
        code, d, _ = run_json(["diff", str(OLD), str(NEW)])
        self.assertEqual(code, 1)
        self.assertFalse(d["same"])
        self.assertEqual(d["flags"]["added"], ["handedOff", "hostActive"])
        self.assertIn("hostWindowFocus", d["events"])
        self.assertIn("hostActive", d["events"])
        removed = [line for line in d["events"]["hostWindowFocus"] if line.startswith("- ")]
        self.assertTrue(any('"goto":"IDLE"' in line and '"arg":0' in line for line in removed), removed)
        self.assertEqual(run(["diff", str(NEW), str(NEW)])[0], 0)

    def test_gen_builtins_check_passes_on_this_tree_and_fails_on_drift(self):
        code, data, _ = run_json(["gen-builtins", "--check"])
        self.assertEqual(code, 0, data)
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            shutil.copytree(REPO_ROOT / "system" / "live-kernel" / "java", root / "system" / "live-kernel" / "java")
            shutil.copytree(SPEC, root / "spec" / "live-policy")
            table = root / "spec" / "live-policy" / "tables" / "home.minusone.ime-focus.json"
            table.write_text(table.read_text(encoding="utf-8").replace("(#143)", "(#143) edited"), encoding="utf-8")
            self.assertEqual(run(["gen-builtins", "--check"], root=root)[0], 1)
            self.assertEqual(run(["gen-builtins"], root=root)[0], 0)
            self.assertEqual(run(["gen-builtins", "--check"], root=root)[0], 0)

    def test_routed_through_haipro_live(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = haipro_hot.main(["live", "policy", "lint", str(NEW)], repo_root=REPO_ROOT)
        self.assertEqual(code, 0)
        self.assertTrue(json.loads(out.getvalue())["ok"])
        self.assertIn("policy", haipro_hot.live_tools(REPO_ROOT))


class PolicyCliOfflineTest(unittest.TestCase):
    def test_usage_errors_exit_2(self):
        self.assertEqual(run([])[0], 2)
        self.assertEqual(run(["replay", "--trace", "x"])[0], 2)
        self.assertEqual(run(["frobnicate"])[0], 2)

    def test_missing_jdk_is_a_clear_error(self):
        from unittest import mock
        with mock.patch.object(policy, "JDK_CANDIDATES", ()), mock.patch.object(policy.shutil, "which", return_value=None):
            with self.assertRaises(policy.ToolchainError):
                policy.find_jdk({"JAVA_HOME": "/nonexistent"})
        with mock.patch.object(policy, "JDK_CANDIDATES", ()), mock.patch.object(policy.shutil, "which", return_value="/usr/bin/javac"):
            with self.assertRaises(policy.ToolchainError):
                policy.find_jdk({})  # the macOS stub without a JDK behind it

    def test_compile_errors_surface_as_toolchain_errors(self):
        def failing(cmd, **kwargs):
            return subprocess.CompletedProcess(cmd, 1, "", "Boom.java:1: error")
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            src = root / "system" / "live-kernel" / "java" / "Boom.java"
            src.parent.mkdir(parents=True)
            src.write_text("class Boom {")
            with self.assertRaises(policy.ToolchainError) as ctx:
                policy.compile_kernel(root, "javac", runner=failing)
            self.assertIn("Boom.java", str(ctx.exception))
            self.assertFalse(any((root / "out").rglob(".complete")))

    def test_kernel_args_map_onto_policy_cli(self):
        ns = policy.build_parser().parse_args(["gen-builtins", "--check"])
        args = policy.kernel_args(ns, REPO_ROOT)
        self.assertEqual(args[0], "gen-builtins")
        self.assertIn("--check", args)
        self.assertTrue(args[args.index("--out") + 1].endswith("com/haipro/live/policy/Builtins.java"))
        ns = policy.build_parser().parse_args(["lint", "a.json"])
        self.assertEqual(policy.kernel_args(ns, REPO_ROOT)[1], "--spec")


if __name__ == "__main__":
    unittest.main()
