"""Verify the evaluator separately from on-device evidence."""
from copy import deepcopy
from contextlib import redirect_stdout
import hashlib
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from flavors.haipro.liveos.acceptance.autonomy import (
    MODEL, MODEL_SHA, RUNNER_SHAS, assess, author_files, broker_evidence, broker_identity, main, verify_freeze,
)


class AutonomyPreflight(unittest.TestCase):
    def setUp(self):
        self.patch = dict(signerPresent=True, trustInstalled=True, autoCut=True, enabled=True,
                          kit=dict(baseBuildId="base"), key=dict(keyId="device"),
                          effective=dict(available=True, baseBuildId="base", buildId="overlay"))
        self.ui = dict(ready=True, kit=dict(baseBuildId="base"),
                       applyPlanSchema="haipro.liveui-plan/1", workspace=dict(clean=True))
        self.host = dict(schema="haipro.live-runtime/1", state="loaded", trustedKeys=["device"], enabled=True,
                         autoCut=True, autoCutReady=True,
                         plan=dict(delivered=True, committed=True, buildId="overlay", layout="split-hbc-overlay"))

    def test_ready_does_not_assert_model_access_or_success(self):
        out = assess(self.patch, self.ui, self.host, True, "agy")
        self.assertTrue(out["configurationChecksSatisfied"])
        self.assertTrue(out["preflightOnly"])
        self.assertFalse(out["activeBrokerVerified"] or out["splitAndKitsPinned"] or out["eligibleForBlindTrial"])
        self.assertIn("SELECTED_ENGINE_UNVERIFIED", assess(self.patch, self.ui, self.host, True, "t3")["problems"])
        self.assertFalse(out["accountChecked"] or out["promptSubmitted"])
        self.assertEqual(["MODEL_RUNTIME_MISSING"], assess(self.patch, self.ui, self.host, False, "agy")["problems"])

    def test_no_success_from_earlier_commit_or_compatible_configuration(self):
        for change in [dict(state="unknown"), dict(trustedKeys=[]), dict(autoCutReady=False), dict(plan=None),
                       dict(plan={**self.host["plan"], "buildId": "old"}),
                       dict(plan={**self.host["plan"], "delivered": False}),
                       dict(plan={**self.host["plan"], "committed": None}),
                       dict(plan={**self.host["plan"], "layout": "single"})]:
            with self.subTest(change=change):
                self.assertFalse(assess(self.patch, self.ui, {**self.host, **change}, True, "agy")["configurationChecksSatisfied"])

    def test_no_success_from_signer_only_or_dirty_workspace(self):
        for field in ("enabled", "trustInstalled", "autoCut", "signerPresent"):
            self.assertFalse(assess({**self.patch, field: False}, self.ui, self.host, True, "agy")["configurationChecksSatisfied"])
        for field in (dict(kit=None), dict(kit=dict(baseBuildId="other")),
                      dict(applyPlanSchema=None), dict(workspace=dict(clean=False))):
            self.assertFalse(assess(self.patch, {**self.ui, **field}, self.host, True, "agy")["configurationChecksSatisfied"])
        for field in (dict(busy=True), dict(pendingBuildId="future"), dict(effective=None)):
            self.assertFalse(assess({**self.patch, **field}, self.ui, self.host, True, "agy")["configurationChecksSatisfied"])
        self.assertFalse(assess({}, {}, {}, False, "agy")["configurationChecksSatisfied"])

    def local(self, runner=None, head="r3"):
        runner = runner or sorted(RUNNER_SHAS)[0]
        self.ui["localAuthor"] = dict(enabled=True, verified=False, model=MODEL, modelSha256=MODEL_SHA,
                                      runnerSha256=runner, busy=False, last={"text": "private-sentinel"})
        self.ui["workspace"]["clean"] = head == "factory"
        self.ui["history"] = dict(head=head, effectiveRev=head, effectiveBuildId="overlay")
        self.history = dict(**self.ui["history"], factory=dict(baseBuildId="base"),
                            workspace=dict(matchesHead=True, unapplied=[]))
        return dict(local_files={"runner": runner, "model.gguf": MODEL_SHA},
                    history=self.history, broker="matched")

    def test_local_author_pins_both_files_and_distinguishes_a_cold_model(self):
        for runner in RUNNER_SHAS:
            config = self.local(runner)
            report = assess(self.patch, self.ui, self.host, False, "agy", **config)
            self.assertTrue(report["configurationChecksSatisfied"])
            self.assertTrue(report["activeBrokerVerified"] and report["localAuthorFilesVerified"])
            self.assertTrue(report["workspaceModified"])
            self.assertFalse(report["workspaceDraft"] or report["eligibleForBlindTrial"] or report["promptSubmitted"])
            self.assertEqual("r3", report["workspaceRevision"])
            self.assertFalse(report["runtimeReportedVerified"])
            self.assertNotIn("private-sentinel", json.dumps(report))
            for path in ("runner", "model.gguf"):
                bad = {**config, "local_files": {**config["local_files"], path: "0" * 64}}
                self.assertFalse(assess(self.patch, self.ui, self.host, False, "agy", **bad)["configurationChecksSatisfied"])
            self.ui["localAuthor"]["verified"] = True
            self.assertTrue(assess(self.patch, self.ui, self.host, False, "agy", **config)["runtimeReportedVerified"])

    def test_local_author_rejects_wrong_route_inactive_engine_or_mismatched_artifacts(self):
        config = self.local(head="factory")
        for installed, engine in ((True, "agy"), (None, "agy"), (False, "t3"), (False, None)):
            self.assertFalse(assess(self.patch, self.ui, self.host, installed, engine, **config)["configurationChecksSatisfied"])
        for change in (dict(busy=True), dict(enabled=False), dict(model="other"), dict(modelSha256="0" * 64),
                       dict(runnerSha256=sorted(RUNNER_SHAS)[1])):
            ui = {**self.ui, "localAuthor": {**self.ui["localAuthor"], **change}}
            self.assertFalse(assess(self.patch, ui, self.host, False, "agy", **config)["configurationChecksSatisfied"])
        for state in ("unknown", "changed"):
            out = assess(self.patch, self.ui, self.host, False, "agy", **{**config, "broker": state})
            self.assertFalse(out["activeBrokerVerified"] or out["configurationChecksSatisfied"])
        self.assertFalse(assess(self.patch, self.ui, self.host, False, "agy")["configurationChecksSatisfied"])

    def test_history_distinguishes_a_local_revision_from_a_draft_or_rollback(self):
        config = self.local()
        unconfirmed = {**self.host, "plan": {**self.host["plan"], "committed": None}}
        self.assertIsNone(assess(self.patch, self.ui, unconfirmed, False, "agy", **config)["workspaceRevision"])
        for change in (dict(head="factory"), dict(effectiveRev=None), dict(effectiveBuildId="old"),
                       dict(pendingRev="r4"), dict(factory=dict(baseBuildId="old")), dict(workspace={}),
                       dict(workspace=dict(matchesHead=True, unapplied=["draft"]))):
            args = {**config, "history": {**self.history, **change}}
            self.assertFalse(assess(self.patch, self.ui, self.host, False, "agy", **args)["configurationChecksSatisfied"])
        self.history["workspace"].update(matchesHead=False, unapplied=["draft"])
        report = assess(self.patch, self.ui, self.host, False, "agy", **config)
        self.assertFalse(report["configurationChecksSatisfied"])
        self.assertTrue(report["workspaceDraft"])
        self.assertEqual(report["workspaceRevision"], "r3")

    def test_only_exact_live_mappings_on_the_same_device_and_inode_count(self):
        path = "/data/local/tmp/test.jar"
        # Linux major 253, minor 257
        header = f"384 {0x10fd01} 642\n"
        row = f"7cfaa-7cfbb r--p 00000000 fd:101 642 {path}"
        def probe(output):
            return broker_identity(lambda *_: output, path)
        self.assertEqual(probe(header + row), (384, 0x10fd01, 642))
        for result in ("", header, header + row + " (deleted)", header + row.replace("fd:101", "fd:102"),
                       header + row.replace("642", "643"), header + row.replace("test.jar", "other.jar")):
            self.assertIsNone(probe(result))
        self.assertEqual(author_files(lambda *args, **kwargs: ""), {})

    def test_art_extracted_dex_cannot_confirm_broker_even_with_a_mapped_resource(self):
        path = "/data/local/tmp/test.jar"
        header = "3935 65029 65548\n"
        mapped = f"01-02 r--p 00000000 fe:05 65548 {path}\n"
        extracted = f"02-03 r--p 00000000 00:00 0 [anon:dalvik-classes.dex extracte...memory from {path}]"

        def probe(rows):
            return broker_identity(lambda *_: header + rows, path)

        identity = probe(mapped)
        self.assertEqual(broker_evidence(identity, identity), "matched")
        self.assertEqual(broker_evidence(identity, None), "unknown")
        for rows in (extracted, mapped + extracted, extracted + "\n" + mapped):
            state = broker_evidence(probe(rows), probe(rows))
            self.assertEqual(state, "anonymous-dex")
            config = {**self.local(), "broker": state}
            report = assess(self.patch, self.ui, self.host, False, "agy", **config)
            self.assertFalse(report["activeBrokerVerified"] or report["configurationChecksSatisfied"])
            self.assertIn("ACTIVE_BROKER_UNCONFIRMED", report["problems"])
            self.assertIn("BROKER_DEX_NOT_FILE_BACKED", report["problems"])

    def test_local_cli_reports_broker_restart_without_echoing_any_prompt_or_account(self):
        config = self.local()
        responses = {"liveui/status": self.ui, "engine/status": {"engine": "agy"}, "hotpatch/status": self.patch,
                     "liveui/history": self.history, "livecap/runtime": self.host}
        jar = "/data/local/tmp/test.jar"
        pids = iter([11, 15])
        def run(cmd, **kwargs):
            command = cmd[-1]
            self.assertNotIn("environ", command)
            self.assertNotIn("accounts/", command)
            if command in ("name", "am get-current-user", "id -u"):
                return "test" if command == "name" else "0"
            if command.startswith("pm path"):
                return "package:/data/app/base.apk"
            if command.startswith("sha256sum"):
                return "a" * 64
            if "model.gguf" in command:
                return "\n".join(f"{v}  {k}" for k, v in config["local_files"].items())
            if "broker.pid" in command:
                return f"{next(pids)} 1 94\n00-01 r--p 0 00:01 94 {jar}"
            if "test -x /system_ext/bin/agy" in command:
                return "no"
            method = command.split("--method ")[1].split()[0]
            return "Result: Bundle[{result=" + json.dumps({"ok": True, "result": responses[method]}) + "}]"
        with TemporaryDirectory() as d:
            pins = Path(d) / "pins"
            pins.write_text("".join("a" * 64 + "  " + name + "\n" for name in
                                    ["TakuAgent.apk", "AgentOSAssistant.apk", "TakuNotebook.apk", "task-broker.jar"]))
            args = ["autonomy", "--local-author", "--serial", "emulator-5554", "--avd", "test",
                    "--broker-jar", jar, "--artifacts", str(pins)]
            out = StringIO()
            with patch("sys.argv", args), patch("subprocess.check_output", side_effect=run), redirect_stdout(out):
                self.assertEqual(2, main())
            self.assertEqual(json.loads(out.getvalue())["activeBrokerEvidence"], "changed")
            self.assertNotIn("private-sentinel", out.getvalue())

    def test_manifest_and_all_three_files_are_pinned(self):
        with TemporaryDirectory() as root:
            folder = Path(root)
            files = folder / "artifacts.sha256"
            files.write_text("test")
            manifest = folder / "manifest.json"

            def digest(path):
                return hashlib.sha256(path.read_bytes()).hexdigest()

            data = {"baseline": {"artifactsSha256": digest(files), "frozenAt": "2026-12-01T00:00:00Z"},
                    "createdAt": "2026-12-01T01:00:00Z", "cases": []}
            for name in ["one", "two"]:
                entry = {"id": name, "sha256": {}}
                for suffix in [".prompt.txt", ".followup.txt", ".check.md"]:
                    path = folder / (name + suffix)
                    path.write_text("test " + name + suffix)
                    entry["sha256"][path.name] = digest(path)
                data["cases"].append(entry)
            manifest.write_text(json.dumps(data))
            original = digest(manifest)
            self.assertEqual(2, verify_freeze(manifest, original, files))
            for mutate in ["duplicate", "early", "reassigned"]:
                changed = deepcopy(data)
                if mutate == "duplicate":
                    changed["cases"][1] = changed["cases"][0]
                if mutate == "early":
                    changed["createdAt"] = data["baseline"]["frozenAt"]
                if mutate == "reassigned":
                    changed["baseline"]["artifactsSha256"] = "0" * 64
                manifest.write_text(json.dumps(changed))
                with self.assertRaises(ValueError):
                    verify_freeze(manifest, digest(manifest), files)
                with self.assertRaises(ValueError):
                    verify_freeze(manifest, original, files)
            manifest.write_text(json.dumps(data))
            (folder / "two.followup.txt").write_text("changed")
            with self.assertRaises(ValueError):
                verify_freeze(manifest, original, files)
