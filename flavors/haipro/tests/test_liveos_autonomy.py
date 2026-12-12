"""Verify the evaluator separately from on-device evidence."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from flavors.haipro.liveos.acceptance.autonomy import assess, verify_freeze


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
