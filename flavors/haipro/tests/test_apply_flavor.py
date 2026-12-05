#!/usr/bin/env python3
"""Host tests for flavors/haipro/apply-flavor.py; no device or network access."""
import contextlib
import importlib.util
import io
import json
import pathlib
import shutil
import tempfile
import unittest

FLAVOR_DIR = pathlib.Path(__file__).resolve().parents[1]
REPO = FLAVOR_DIR.parents[1]
SPEC = importlib.util.spec_from_file_location("haipro_apply_flavor", FLAVOR_DIR / "apply-flavor.py")
FLAVOR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(FLAVOR)

COPIED = (
    "flavors/haipro/flavor.json",
    "flavors/haipro/ota-manifest.template.json",
    "image/product-branding.json",
    "image/updater/manifest.json",
    "system/assistant/AndroidManifest.xml",
    FLAVOR.AGENT_SKILLS,
    FLAVOR.SKILLS_DIR + "/haipro-personal-workflow/SKILL.md",
)


def run(*args):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = FLAVOR.main(list(args))
    return code, out.getvalue(), err.getvalue()


class Fixture(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.temp.name)
        for name in COPIED:
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(REPO / name, target)
        self.out = self.root / "rendered"

    def tearDown(self):
        self.temp.cleanup()

    def edit_json(self, name, change):
        path = self.root / name
        data = json.loads(path.read_text())
        change(data)
        path.write_text(json.dumps(data, indent=2) + "\n")

    def check(self, *extra):
        return run("--root", str(self.root), "--check", *extra)


class RepositoryCheck(unittest.TestCase):
    def test_repository_flavor_passes_check(self):
        code, out, err = run("--check")
        self.assertEqual(code, 0, err)
        self.assertIn("passed", out)

    def test_committed_template_matches_flavor(self):
        flavor = FLAVOR.load_flavor(REPO)
        self.assertEqual((FLAVOR_DIR / FLAVOR.TEMPLATE_NAME).read_text(), FLAVOR.dump(FLAVOR.render_template(flavor)))


class CheckMode(Fixture):
    def test_check_is_read_only(self):
        before = {p: p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        code, _, err = self.check()
        self.assertEqual(code, 0, err)
        after = {p: p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        self.assertEqual(before, after)
        self.assertFalse(self.out.exists())

    def test_template_drift_is_reported(self):
        self.edit_json("flavors/haipro/flavor.json", lambda d: d["ota"].update(channel="haipro-beta"))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        self.assertIn("drifted", err)

    def test_missing_skill_registration_is_reported(self):
        path = self.root / FLAVOR.AGENT_SKILLS
        path.write_text(path.read_text().replace(',\n            "haipro-personal-workflow"', ""))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        self.assertIn("not registered", err)

    def test_secrets_in_flavor_layer_are_reported(self):
        samples = {
            "key.txt": "-----BEGIN " + "RSA PRIVATE KEY-----",
            "token.txt": "token=" + "ghp_" + "a" * 36,
            "mail.txt": "owner " + "someone" + "@" + "example.com",
            "phone.txt": "call " + "138" + "00138000",
            "ip.txt": "host " + "192.168" + ".1.20",
        }
        for name, text in samples.items():
            (self.root / "flavors/haipro" / name).write_text(text + "\n")
        code, _, err = self.check()
        self.assertEqual(code, 1)
        for label in ("private key block", "GitHub token", "email address", "mobile phone number", "private IPv4"):
            self.assertIn(label, err)

    def test_loopback_address_is_not_a_private_host(self):
        # The bridge's loopback bind identifies no machine; other 127/8 and 10/8 addresses still count.
        (self.root / "flavors/haipro" / "loopback.txt").write_text("bind " + "127.0" + ".0.1\n")
        code, _, err = self.check()
        self.assertEqual(code, 0, err)
        for sample in ("127.0" + ".0.2", "10.1" + ".2.3"):
            (self.root / "flavors/haipro" / "loopback.txt").write_text("bind " + sample + "\n")
            code, _, err = self.check()
            self.assertEqual(code, 1)
            self.assertIn("private IPv4", err)

    def test_invalid_ota_override_fails_check(self):
        # Credential and private-IP samples are concatenated so the flavor scan does not flag this file.
        for url in ("http://ota.example.org", "https://user:pw" + "@ota.example.org", "https://localhost/x",
                    "https://10.0" + ".0.5/ota", "https://ota.example.org/?k=v", "https://box.internal/ota"):
            code, _, err = self.check("--ota-url", url)
            self.assertEqual(code, 1, url)


class CorePackageProtection(Fixture):
    def test_renamed_upstream_product_is_refused(self):
        self.edit_json("image/product-branding.json", lambda d: d.update(productName="HaiProOS"))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        self.assertIn("productName", err)
        code, _, err = run("--root", str(self.root), "--out", str(self.out))
        self.assertEqual(code, 1)
        self.assertFalse(self.out.exists())

    def test_updater_package_is_protected(self):
        self.edit_json("image/updater/manifest.json", lambda d: d.update(packageName="dev.haipro.updater"))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        self.assertIn("Updater packageName", err)

    def test_assistant_package_and_authorities_are_protected(self):
        path = self.root / "system/assistant/AndroidManifest.xml"
        original = path.read_text()
        path.write_text(original.replace('package="org.agentos.assistant"', 'package="dev.haipro.assistant"'))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        self.assertIn("Assistant package", err)
        path.write_text(original.replace('"org.agentos.assistant.permissions"', '"dev.haipro.permissions"'))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        self.assertIn("authorities", err)

    def test_flavor_cannot_declare_package_overrides(self):
        self.edit_json("flavors/haipro/flavor.json", lambda d: d["branding"].update(packageName="dev.haipro"))
        code, _, err = self.check()
        self.assertEqual(code, 1)
        flavor = json.loads((REPO / "flavors/haipro/flavor.json").read_text())
        flavor["ota"]["authority"] = "dev.haipro.ota"
        with self.assertRaises(FLAVOR.FlavorError):
            FLAVOR.validate_flavor(flavor)

    def test_flavor_skill_cannot_take_upstream_prefix(self):
        flavor = json.loads((REPO / "flavors/haipro/flavor.json").read_text())
        flavor["builtinSkills"] = ["taku-personal"]
        with self.assertRaises(FLAVOR.FlavorError):
            FLAVOR.validate_flavor(flavor)


class ApplyMode(Fixture):
    def apply(self, *extra):
        return run("--root", str(self.root), "--out", str(self.out), *extra)

    def test_apply_is_idempotent(self):
        code, out, err = self.apply()
        self.assertEqual(code, 0, err)
        self.assertNotIn("updated   flavors/haipro/ota-manifest.template.json", out)
        snapshot = {p: p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        code, out, err = self.apply()
        self.assertEqual(code, 0, err)
        self.assertNotIn("updated", out)
        self.assertEqual(snapshot, {p: p.read_bytes() for p in self.root.rglob("*") if p.is_file()})

    def test_apply_regenerates_missing_template_and_leaves_upstream_untouched(self):
        (self.root / "flavors/haipro" / FLAVOR.TEMPLATE_NAME).unlink()
        protected = [self.root / n for n in COPIED[2:]]
        before = [p.read_bytes() for p in protected]
        code, out, err = self.apply()
        self.assertEqual(code, 0, err)
        self.assertIn("updated   flavors/haipro/ota-manifest.template.json", out)
        self.assertEqual(before, [p.read_bytes() for p in protected])
        self.assertEqual(self.check()[0], 0)

    def test_rendered_outputs(self):
        self.assertEqual(self.apply()[0], 0)
        brand = json.loads((self.root / "image/product-branding.json").read_text())
        manifest = json.loads((self.out / "ota-manifest.json").read_text())
        self.assertEqual(manifest["channel"], "haipro")
        self.assertEqual(manifest["uri"],
                         "https://ota.haipro.dev/taku-os/os-update/v1/haipro/{device}/{type}/{incr}")
        self.assertEqual(manifest["displayVersion"], "HaiPro OS " + brand["productVersion"])
        self.assertEqual(manifest["updaterPackage"], "org.lineageos.updater")
        branding = json.loads((self.out / "branding.json").read_text())
        self.assertEqual(branding["displayName"], "HaiPro OS")
        self.assertEqual(branding["upstream"]["productName"], "TakuOS")

    def test_ota_url_override(self):
        code, _, err = self.apply("--ota-url", "https://updates.example.org/haipro/")
        self.assertEqual(code, 0, err)
        manifest = json.loads((self.out / "ota-manifest.json").read_text())
        self.assertEqual(manifest["otaBaseUrl"], "https://updates.example.org/haipro")
        self.assertEqual(manifest["uri"], "https://updates.example.org/haipro/os-update/v1/haipro/{device}/{type}/{incr}")
        template = json.loads((self.root / "flavors/haipro" / FLAVOR.TEMPLATE_NAME).read_text())
        self.assertEqual(template["defaultOtaBaseUrl"], "https://ota.haipro.dev/taku-os")

    def test_invalid_ota_override_writes_nothing(self):
        code, _, err = self.apply("--ota-url", "http://ota.example.org")
        self.assertEqual(code, 1)
        self.assertIn("https", err)
        self.assertFalse((self.out / "ota-manifest.json").exists())


if __name__ == "__main__":
    unittest.main()
