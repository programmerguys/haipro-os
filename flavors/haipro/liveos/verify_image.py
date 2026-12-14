# SPDX-License-Identifier: Apache-2.0
"""Read locked tokay sources and inventory a target-files ZIP without extracting it.

Entries describe packaging only. APEX contents, mounted images, linked aliases,
device identity and running code are not inferred from ZIP filenames.
"""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import stat
import xml.etree.ElementTree as ET
import zipfile
import zlib


# Same tokay A/B set as image/mixed_build.py:audit. RADIO images are additional.
AB_PARTITIONS = frozenset({
    "boot", "init_boot", "dtbo", "pvmfw", "vendor_boot", "vendor_kernel_boot",
    "vbmeta", "vbmeta_system", "vbmeta_vendor", "system", "system_ext", "product",
    "system_dlkm", "vendor", "vendor_dlkm",
})
TREES = {"SYSTEM", "SYSTEM_EXT", "SYSTEM_OTHER", "PRODUCT", "VENDOR", "ODM",
         "ROOT", "SYSTEM_DLKM", "VENDOR_DLKM", "ODM_DLKM", "BOOT", "INIT_BOOT",
         "VENDOR_BOOT", "VENDOR_KERNEL_BOOT", "RECOVERY"}
METADATA_LIMIT = 1024 * 1024
EXAMPLES = 3


def _input(root: Path, name: str, evidence: list[str]) -> bytes:
    path = (root / name).resolve()
    if not path.is_relative_to(root) or not path.is_file():
        raise ValueError(f"missing or external input {name}")
    evidence.append(name)
    return path.read_bytes()


def _sources(root: Path, report: dict) -> None:
    evidence, blockers = report["evidence"], report["blockers"]
    for key in ("platform", "devices", "kernel"):
        check = report["manifest_checks"][key] = {"verified": False}
        kernel = key == "kernel"
        try:
            lock_name = "image/kernel-source-lock.json" if kernel else "image/source-lock.json"
            lock = json.loads(_input(root, lock_name, evidence))
            raw = _input(root, f"image/manifests/{key}.xml", evidence)
            check["sha256"] = hashlib.sha256(raw).hexdigest()
            if check["sha256"] != lock[f"{key}ManifestSha256"]:
                raise ValueError("manifest digest differs from lock")
            manifest = ET.fromstring(raw)
            projects = manifest.findall("project")
            paths = {p.attrib["path"]: p for p in projects}
            check["projects"] = len(projects)
            if (manifest.tag != "manifest" or not paths or len(paths) != len(projects)
                    or not all(re.fullmatch(r"[0-9a-f]{40}", p.get("revision", "")) for p in projects)):
                raise ValueError("missing, duplicate or unpinned project")
            if key != "devices":
                anchor = "manifest" if kernel else "android"
                if paths[anchor].get("revision") != lock["manifestCommit"]:
                    raise ValueError("manifest repository revision differs from lock")
            if key != "platform":
                repo_key = "name" if kernel else "repo"
                locked = {r["path"]: (r[repo_key], r["revision"]) for r in lock["repositories"]}
                actual = {path: (node.get("name"), node.get("revision")) for path, node in paths.items()}
                if len(locked) != len(lock["repositories"]) or locked != actual:
                    raise ValueError("repository set or revision differs from lock")
            if kernel:
                build, prebuilt = lock["build"], lock["prebuiltInputs"]
                gki = paths[build["gkiSourcePath"]]
                builder = _input(root, "image/build-kernel.sh", evidence).decode()
                installer = _input(root, "image/install-kernel.py", evidence).decode()
                linked = {node.get("dest") for node in manifest.iter("linkfile")}
                if (gki.get("upstream") != "refs/tags/" + build["gkiSourceTag"]
                        or build["entrypoint"].removeprefix("./") not in linked
                        or build["entrypoint"] not in builder or build["distribution"] not in builder
                        or "kernel-artifacts.json" not in installer):
                    raise ValueError("GKI or kernel build inputs differ")
                report["kernel_inputs"] = {
                    "gki_revision": gki.get("revision"), "gki_tag": build["gkiSourceTag"],
                    "signed_gki_build": prebuilt["signedGkiBuild"], "fips_build": prebuilt["fips140Build"],
                    "entrypoint": build["entrypoint"], "distribution": build["distribution"],
                }
            check["verified"] = True
        except (OSError, ValueError, KeyError, TypeError, AttributeError, ET.ParseError) as exc:
            check["error"] = str(exc)
            blockers.append(f"{key.upper()}_SOURCE_UNVERIFIED")


def _product_files(root: Path, report: dict) -> dict[str, str]:
    """Literal PRODUCT_COPY_FILES and the app-kit foreach in the pinned product."""
    make = _input(root, "image/taku-core.mk", report["evidence"]).decode()
    make = re.sub(r"(?m)#.*$", "", make).replace("\\\n", " ")
    report["lock_overlays"] = sorted({
        token for line in re.findall(r"(?m)^PRODUCT_PACKAGES\s*\+=\s*(.*)$", make)
        for token in line.split() if token.startswith("TakuLockscreen") and token.endswith("Overlay")
    })
    assignments = re.findall(r"(?m)^PRODUCT_COPY_FILES\s*\+=\s*(.*)$", make)
    entries = []
    for rule in assignments:
        for source, partition, dest in re.findall(
                r"vendor/taku/([^:\s]+):\$\(TARGET_COPY_OUT_([A-Z_]+)\)/(\S+)", rule):
            if "$(file)" in source:
                if ("cat vendor/taku/image/app-kit-files.txt" not in rule or
                        source != "tooling/app-kit/$(file)" or dest != "etc/taku/app-kit/$(file))"):
                    raise ValueError("unrecognized app-kit product copy")
                names = _input(root, "image/app-kit-files.txt", report["evidence"]).decode().splitlines()
                if not names:
                    raise ValueError("empty app-kit input list")
                entries.extend(("tooling/app-kit/" + name, partition + "/etc/taku/app-kit/" + name)
                               for name in names)
            else:
                entries.append((source, partition + "/" + dest))
    if not entries or "image/app-kit-files.txt" not in report["evidence"]:
        raise ValueError("missing product copy rules")
    copies = {}
    for source, target in entries:
        if (source in copies or target in copies.values()
                or any(part in {"", ".", ".."} for name in (source, target) for part in name.split("/"))
                or any(ch in source + target for ch in ("\\", "$", ":"))):
            raise ValueError(f"invalid or duplicate product copy {source!r}")
        item = root / source
        if item.is_symlink() or not item.resolve().is_relative_to(root) or not item.is_file():
            raise ValueError(f"missing product source {source!r}")
        copies[source] = target
    return copies


def _layer(name: str) -> str | None:
    tree, _, rel = name.partition("/")
    path = PurePosixPath(rel)
    leaf = path.name
    if not rel:
        return None
    if tree in {"RADIO", "PVMFW"} or (tree in TREES and "firmware" in path.parts):
        return "bootloader" if leaf.startswith("bootloader") else "firmware"
    if tree in {"IMAGES", "PREBUILT_IMAGES"}:
        if leaf in {"boot.img", "init_boot.img", "vendor_boot.img", "vendor_kernel_boot.img",
                    "recovery.img", "dtbo.img"}:
            return "boot"
        if leaf.startswith("vbmeta") and leaf.endswith(".img"):
            return "avb"
        if leaf == "pvmfw.img":
            return "firmware"
        if leaf.startswith("bootloader"):
            return "bootloader"
        if path.stem in AB_PARTITIONS | {"system_other", "super_empty", "unsparse_super_empty",
                                         "userdata", "super", "odm", "odm_dlkm"} and path.suffix in {".img", ".map"}:
            return "partition_images"
        return None
    if tree in {"META", "OTA", "INSTALL"}:
        return "metadata"
    if tree not in TREES:
        return None
    if tree == "SYSTEM_EXT" and rel.startswith("etc/taku/app-kit/"):
        return "app_kit"
    if "overlay" in path.parts and leaf.endswith(".apk"):
        return "resource_overlays"
    if tree == "PRODUCT" and rel.startswith(("media/taku/lockscreen/", "fonts/taku/")):
        return "product_assets"
    if re.search(r"\.ko(?:\.(?:xz|gz|zst|lz4))?$", leaf):
        return "kernel_modules"
    if leaf in {"kernel", "Image", "Image.gz", "vmlinux"}:
        return "kernel"
    if leaf == "init" or leaf.endswith(".rc") or leaf.startswith("fstab"):
        return "init"
    if "selinux" in path.parts or leaf == "sepolicy":
        return "sepolicy"
    if leaf.endswith((".apex", ".capex")):
        return "apex"
    if leaf.startswith(("libart.", "dex2oat", "com.android.art.")):
        return "art"
    if "hw" in path.parts or "vintf" in path.parts or leaf.startswith("android.hardware."):
        return "hal"
    if leaf in {"libc.so", "libdl.so", "libm.so", "linker", "linker64"}:
        return "bionic"
    if leaf in {"services.jar", "system_server"}:
        return "system_server"
    if leaf.startswith("app_process"):
        return "zygote"
    if leaf.startswith(("taku-", "agentos-", "haipro-")):
        return "runtime"
    if leaf.endswith(".apk"):
        return "apps"
    if leaf.endswith((".jar", ".dex", ".art", ".oat", ".odex", ".vdex")):
        return "framework" if "framework" in path.parts else "managed_code"
    if leaf.endswith(".so"):
        return "native_libraries"
    if "bin" in path.parts or "xbin" in path.parts:
        return "executables"
    if tree in {"BOOT", "INIT_BOOT", "VENDOR_BOOT", "VENDOR_KERNEL_BOOT", "RECOVERY"}:
        return "boot"
    if path.parts and (path.parts[0] in {"etc", "usr", "fonts", "media", "overlay"} or leaf == "build.prop"):
        return "partition_data"
    return None


def _members(archive: zipfile.ZipFile) -> dict[str, zipfile.ZipInfo]:
    files, dirs, offsets = {}, set(), set()
    for entry in archive.infolist():
        name = entry.filename.removesuffix("/")
        parts = name.split("/")
        if (entry.orig_filename != entry.filename or "\\" in name or ":" in parts[0]
                or any(segment in {"", ".", ".."} for segment in parts)
                or any(ord(ch) < 32 for ch in name)):
            raise ValueError("unsafe ZIP member")
        if name in files or name in dirs or entry.header_offset in offsets:
            raise ValueError("duplicate ZIP member or local header")
        offsets.add(entry.header_offset)
        if entry.is_dir():
            dirs.add(name)
        else:
            files[name] = entry
    for name in files.keys() | dirs:
        if any(str(parent) in files for parent in PurePosixPath(name).parents):
            raise ValueError("file used as ZIP directory")
    return files


def _metadata(archive: zipfile.ZipFile, entry: zipfile.ZipInfo) -> str:
    if entry.file_size > METADATA_LIMIT or stat.S_ISLNK(entry.external_attr >> 16):
        raise ValueError("oversize or linked metadata")
    with archive.open(entry) as stream:
        raw = stream.read(METADATA_LIMIT + 1)
    if len(raw) != entry.file_size:
        raise ValueError("incomplete metadata")
    return raw.decode("utf-8")


def _target(archive: zipfile.ZipFile) -> dict:
    files = _members(archive)
    blockers, inventory, partitions = [], {}, Counter()
    unknown = {"count": 0, "examples": []}
    actual = set()
    for name in sorted(files):
        entry = files[name]
        linked = stat.S_ISLNK(entry.external_attr >> 16)
        layer = "symlinks" if linked else _layer(name)
        group = inventory.setdefault(layer, {"count": 0, "examples": []}) if layer else unknown
        group["count"] += 1
        if len(group["examples"]) < EXAMPLES:
            group["examples"].append(name)
        tree = name.partition("/")[0]
        if tree in TREES or tree in {"RADIO", "IMAGES", "PVMFW", "PREBUILT_IMAGES", "META", "OTA", "INSTALL"}:
            partitions[tree] += 1
        if not linked and entry.file_size and name.endswith(".img") and name.count("/") == 1:
            if tree in {"IMAGES", "RADIO"}:
                actual.add(name)
    missing = sorted(part for part in AB_PARTITIONS if f"IMAGES/{part}.img" not in actual)
    if missing:
        blockers.append("MISSING_PARTITION_IMAGES")
    if unknown["count"]:
        blockers.append("UNRECOGNIZED_TARGET_MEMBERS")
    radio = {PurePosixPath(name).stem for name in actual if name.startswith("RADIO/")}
    if not radio:
        blockers.append("RADIO_IMAGES_UNVERIFIED")
    if radio & AB_PARTITIONS:
        blockers.append("RADIO_PARTITION_OVERLAP")
    ab = files.get("META/ab_partitions.txt")
    if ab is None:
        blockers.append("AB_METADATA_MISSING")
    else:
        listed = _metadata(archive, ab).split()
        if len(set(listed)) != len(listed) or set(listed) != AB_PARTITIONS | radio:
            blockers.append("AB_PARTITION_MISMATCH")
    config = files.get("META/kernel_configs.txt")
    livepatch = "unknown"
    if config is not None:
        flags = [line for line in _metadata(archive, config).splitlines()
                 if line.startswith("CONFIG_LIVEPATCH=") or line == "# CONFIG_LIVEPATCH is not set"]
        if flags == ["CONFIG_LIVEPATCH=y"]:
            livepatch = "enabled"
        elif flags in (["# CONFIG_LIVEPATCH is not set"], ["CONFIG_LIVEPATCH=n"]):
            livepatch = "disabled"
        elif flags:
            blockers.append("INVALID_LIVEPATCH_CONFIG")
    if livepatch != "enabled":
        blockers.append("KERNEL_LIVEPATCH_" + livepatch.upper())
    return dict(inventory=inventory, blockers=blockers, unrecognized=unknown, entries=len(files),
                missing_partitions=missing, partition_counts=dict(partitions), kernel_livepatch=livepatch)


def inspect_image(repo_root: Path, target_files: Path | None = None) -> dict:
    root = Path(repo_root).resolve()
    report = dict(schema="haipro.image-consumers/1", status="source_only", hot=False,
                  manifest_checks={}, kernel_inputs={}, inventory={}, evidence=[], blockers=[],
                  entries=0, unrecognized={"count": 0, "examples": []}, partition_counts={})
    _sources(root, report)
    try:
        report["product_copies"] = _product_files(root, report)
    except (OSError, ValueError, RuntimeError) as exc:
        report.update(product_copies={}, product_error=str(exc))
        report["blockers"].append("PRODUCT_SOURCE_UNVERIFIED")
    if target_files is None:
        report["blockers"].append("TARGET_FILES_MISSING")
    else:
        try:
            path = Path(target_files).resolve()
            if not path.is_file():
                raise ValueError("expected a target-files ZIP")
            with zipfile.ZipFile(path) as archive:
                data = _target(archive)
                normal = {item.filename for item in archive.infolist() if not item.is_dir()
                          and not stat.S_ISLNK(item.external_attr >> 16) and item.file_size}
                data["missing_product_entries"] = sorted(set(report["product_copies"].values()) - normal)
                present = {PurePosixPath(name).stem for name in normal
                           if name.startswith("SYSTEM_EXT/overlay/") and name.endswith(".apk")}
                data["missing_lock_overlays"] = sorted(set(report.get("lock_overlays", ())) - present)
                if data["missing_lock_overlays"]:
                    data["blockers"].append("MISSING_LOCK_OVERLAYS")
                if data["missing_product_entries"]:
                    data["blockers"].append("MISSING_PRODUCT_ENTRIES")
            report["blockers"].extend(data.pop("blockers"))
            report.update(data, status="inventory_only")
            report["evidence"].append(str(path.relative_to(root)) if path.is_relative_to(root) else path.name)
        except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, EOFError, zlib.error) as exc:
            report.update(status="invalid_target", error=str(exc))
            report["blockers"].append("INVALID_TARGET_FILES")
    report["evidence"] = list(dict.fromkeys(report["evidence"]))
    report["blockers"].extend(["IMAGE_PROVENANCE_UNVERIFIED", "DEVICE_CUTOVER_UNVERIFIED"])
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[3])
    parser.add_argument("--target-files", type=Path)
    args = parser.parse_args()
    print(json.dumps(inspect_image(args.repo_root, args.target_files), indent=2))
