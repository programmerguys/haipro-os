# SPDX-License-Identifier: Apache-2.0
"""Source-lock and read-only target-files inventory regressions."""

from __future__ import annotations

import json
from pathlib import Path
import runpy
import shutil
import stat
import sys
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "flavors" / "haipro"))
from liveos.verify_image import AB_PARTITIONS, inspect_image  # noqa: E402


class ImageInputsTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)

    def test_locked_sources_never_imply_a_physical_image(self):
        report = inspect_image(ROOT)
        self.assertEqual(report["status"], "source_only")
        self.assertFalse(report["hot"])
        self.assertEqual(report["inventory"], {})
        self.assertIn("TARGET_FILES_MISSING", report["blockers"])
        self.assertIn("DEVICE_CUTOVER_UNVERIFIED", report["blockers"])
        self.assertEqual(set(report["manifest_checks"]), {"platform", "devices", "kernel"})
        for check in report["manifest_checks"].values():
            self.assertTrue(check["verified"], check)
            self.assertGreater(check["projects"], 0)
        self.assertTrue(report["kernel_inputs"]["signed_gki_build"])
        self.assertIn("image/build-kernel.sh", report["evidence"])
        self.assertTrue(all(not Path(item).is_absolute() for item in report["evidence"]))

    def test_ab_set_matches_the_product_builder(self):
        mixed = runpy.run_path(str(ROOT / "image/mixed_build.py"))
        expected = mixed["DYNAMIC"] | mixed["ROOT_CHAIN"] | mixed["ROOT_HASHES"] | {"vbmeta"}
        self.assertEqual(AB_PARTITIONS, expected)

    def test_missing_repo_and_target_are_reported(self):
        report = inspect_image(self.work, self.work / "missing.zip")
        for key in ("PLATFORM_SOURCE_UNVERIFIED", "DEVICES_SOURCE_UNVERIFIED",
                    "KERNEL_SOURCE_UNVERIFIED", "INVALID_TARGET_FILES"):
            self.assertIn(key, report["blockers"])
        self.assertFalse(report["hot"])

    def test_hash_revision_and_builder_drift_are_independent_failures(self):
        image = self.work / "image"
        shutil.copytree(ROOT / "image/manifests", image / "manifests")
        for name in ("source-lock.json", "kernel-source-lock.json", "build-kernel.sh", "install-kernel.py"):
            shutil.copy(ROOT / "image" / name, image / name)
        self.assertTrue(inspect_image(self.work)["manifest_checks"]["kernel"]["verified"])
        (image / "manifests/platform.xml").write_bytes(b"<manifest/>")
        lock = json.loads((image / "source-lock.json").read_text())
        lock["repositories"][0]["revision"] = "0" * 40
        (image / "source-lock.json").write_text(json.dumps(lock))
        (image / "build-kernel.sh").write_text("exit 0")
        report = inspect_image(self.work)
        checks = report["manifest_checks"]
        self.assertIn("digest", checks["platform"]["error"])
        self.assertIn("revision", checks["devices"]["error"])
        self.assertIn("build inputs", checks["kernel"]["error"])
        self.assertFalse(any(item["verified"] for item in checks.values()))

    def archive(self, entries):
        path = self.work / "sample.zip"
        with warnings.catch_warnings(), zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
            warnings.filterwarnings("ignore", message="Duplicate name")
            for name, payload in entries:
                archive.writestr(name, payload)
        return path

    def test_each_member_has_one_bucket_and_no_extraction_or_payload_read(self):
        items = [(f"IMAGES/{part}.img", b"image") for part in AB_PARTITIONS]
        declared = inspect_image(ROOT)
        items.extend((dest, b"payload") for dest in declared["product_copies"].values())
        for role in ("Framework", "SystemUI"):
            module = "TakuLockscreen" + role + "Overlay"
            items.append((f"SYSTEM_EXT/overlay/{module}/{module}.apk", b"RRO"))
        items.extend([
            ("RADIO/bootloader.img", b"boot"), ("RADIO/radio.img", b"radio"),
            ("META/ab_partitions.txt", "\n".join(sorted(AB_PARTITIONS | {"bootloader", "radio"}))),
            ("META/kernel_configs.txt", "CONFIG_LIVEPATCH=y\n"),
            ("SYSTEM/", b""), ("SYSTEM/framework/services.jar", b"services"),
            ("BOOT/kernel", b"gki"), ("INIT_BOOT/RAMDISK/init", b"init"),
            ("VENDOR_DLKM/lib/modules/sample.ko.xz", b"module"),
            ("VENDOR/bin/hw/android.hardware.camera.provider-service", b"service"),
            ("VENDOR/etc/vintf/manifest.xml", b"xml"),
            ("SYSTEM/apex/com.android.runtime.apex", b"container"),
            ("SYSTEM/lib64/libart.so", b"art"), ("SYSTEM/bin/linker64", b"bionic"),
            ("SYSTEM_EXT/framework/agentos-task-broker.jar", b"jar"),
            ("SYSTEM/app/Example/Example.apk", b"apk"),
        ])
        path = self.archive(items)
        original = zipfile.ZipFile.open

        def only_metadata(archive, member, *args, **kwargs):
            self.assertIn(member.filename, ("META/ab_partitions.txt", "META/kernel_configs.txt"))
            return original(archive, member, *args, **kwargs)

        with patch.object(zipfile.ZipFile, "open", only_metadata):
            report = inspect_image(ROOT, path)
        self.assertEqual(list(self.work.iterdir()), [path])
        self.assertEqual(report["status"], "inventory_only", report)
        self.assertFalse(report["hot"])
        self.assertEqual(report["missing_partitions"], [])
        self.assertEqual(report["missing_product_entries"], [])
        self.assertEqual(report["missing_lock_overlays"], [])
        self.assertEqual(report["inventory"]["resource_overlays"]["count"], 2)
        self.assertEqual(report["inventory"]["app_kit"]["count"], 14)
        self.assertEqual(report["inventory"]["product_assets"]["count"], 6)
        self.assertEqual(report["unrecognized"]["count"], 0)
        self.assertEqual(report["kernel_livepatch"], "enabled")
        self.assertEqual(report["inventory"]["hal"]["count"], 2)
        for layer in ("boot", "bootloader", "avb", "firmware", "kernel", "kernel_modules", "init",
                      "apex", "bionic", "runtime", "system_server", "art", "apps"):
            self.assertIn(layer, report["inventory"])
        self.assertEqual(sum(group["count"] for group in report["inventory"].values()), len(items) - 1)
        self.assertEqual(report["entries"], len(items) - 1)
        self.assertEqual(set(report["blockers"]), {"IMAGE_PROVENANCE_UNVERIFIED", "DEVICE_CUTOVER_UNVERIFIED"})

    def test_product_copy_paths_and_independent_overlay_must_be_present(self):
        items = [("SYSTEM_EXT/overlay/TakuLockscreenSystemUIOverlay.apk", b"apk"),
                 ("SYSTEM_EXT/etc/taku/app-kit/menu-app/template/menu.js", b"js"),
                 ("PRODUCT/media/taku/lockscreen/default_lock_wallpaper.jpg", b"")]
        report = inspect_image(ROOT, self.archive(items))
        self.assertEqual(report["missing_lock_overlays"], ["TakuLockscreenFrameworkOverlay"])
        self.assertIn("MISSING_LOCK_OVERLAYS", report["blockers"])
        self.assertIn("MISSING_PRODUCT_ENTRIES", report["blockers"])
        self.assertIn(items[2][0], report["missing_product_entries"])
        self.assertNotIn(items[1][0], report["missing_product_entries"])
        self.assertEqual(report["product_copies"]["tooling/app-kit/menu-app/template/menu.js"], items[1][0])

    def test_app_kit_list_cannot_alias_an_entry_or_leave_the_product_root(self):
        image = self.work / "image"
        image.mkdir()
        shutil.copy(ROOT / "image/taku-core.mk", image)
        shutil.copytree(ROOT / "image/runtime", image / "runtime")
        for value in ("../outside", "/absolute", "unsafe//filename"):
            (image / "app-kit-files.txt").write_text(value + "\n")
            report = inspect_image(self.work)
            self.assertIn("PRODUCT_SOURCE_UNVERIFIED", report["blockers"])
            self.assertIn("invalid or duplicate", report["product_error"])

    def test_unknown_tree_and_partition_drift_cannot_disappear(self):
        items = [(f"NEWPARTITION/file-{i}.so", b"x") for i in range(8)]
        items.extend([("IMAGES/boot.img", b""), ("META/ab_partitions.txt", "boot\nboot\n"),
                      ("META/kernel_configs.txt", "# CONFIG_LIVEPATCH is not set\n")])
        report = inspect_image(ROOT, self.archive(items))
        self.assertEqual(report["unrecognized"]["count"], 8)
        self.assertEqual(len(report["unrecognized"]["examples"]), 3)
        self.assertIn("boot", report["missing_partitions"])
        for key in ("UNRECOGNIZED_TARGET_MEMBERS", "MISSING_PARTITION_IMAGES",
                    "AB_PARTITION_MISMATCH", "RADIO_IMAGES_UNVERIFIED", "KERNEL_LIVEPATCH_DISABLED"):
            self.assertIn(key, report["blockers"])

    def test_invalid_archives_never_return_a_partial_inventory(self):
        for bad in ("../escape", "/absolute", "C:/boot", "SYSTEM/./x", "SYSTEM//x", "SYSTEM/../x",
                    "SYSTEM\\x", "SYSTEM/x", "SYSTEM/x/child", "SYSTEM/x/"):
            with self.subTest(bad=bad):
                path = self.archive([("SYSTEM/x", b"first"), (bad, b"bad")])
                report = inspect_image(ROOT, path)
                self.assertEqual(report["inventory"], {})
                self.assertIn("INVALID_TARGET_FILES", report["blockers"])
        path.write_bytes(b"not a ZIP archive")
        self.assertEqual(inspect_image(ROOT, path)["status"], "invalid_target")

    def test_conflicting_metadata_is_not_evidence_of_an_enabled_runtime(self):
        archive = self.archive([
            ("IMAGES/boot.img", b"first"), ("RADIO/boot.img", b"second"),
            ("META/kernel_configs.txt", "CONFIG_LIVEPATCH=y\n# CONFIG_LIVEPATCH is not set\n"),
            ("SYSTEM/apex/com.android.art.capex", b"opaque"),
        ])
        report = inspect_image(ROOT, archive)
        self.assertIn("RADIO_PARTITION_OVERLAP", report["blockers"])
        self.assertIn("INVALID_LIVEPATCH_CONFIG", report["blockers"])
        self.assertEqual(report["kernel_livepatch"], "unknown")
        self.assertEqual(report["inventory"]["apex"]["count"], 1)

    def test_do_not_count_linked_artifacts_as_boot_images_or_read_linked_metadata(self):
        link = zipfile.ZipInfo("IMAGES/boot.img")
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        report = inspect_image(ROOT, self.archive([(link, "../payload")]))
        self.assertEqual(report["inventory"]["symlinks"]["count"], 1)
        self.assertIn("boot", report["missing_partitions"])
        metadata = zipfile.ZipInfo("META/ab_partitions.txt")
        metadata.external_attr = link.external_attr
        for entry in ((metadata, "../payload"), ("META/kernel_configs.txt", b"x" * 1048577)):
            report = inspect_image(ROOT, self.archive([entry]))
            self.assertEqual(report["status"], "invalid_target")


if __name__ == "__main__":
    unittest.main()
