#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Classifies a shell-unit candidate APK against its golden copy (spec §2.6), and reads APK signer certificates.

    code-only   manifest bytes equal and every golden resource name keeps its ID  -> restart the one process
    res-drift   manifest equal, some resource ID moved or vanished                 -> restart + rebuild overlay idmaps
    manifest    AndroidManifest.xml bytes differ (components, permissions, version) -> stop && start (opt-in)

Resource names come from resources.arsc, parsed here without aapt2: string pools (UTF-8 / UTF-16), package, type
spec and type chunks, including sparse (FLAG_SPARSE), 16-bit offset (FLAG_OFFSET16) and compact entries, so the
tables aapt2 writes for Android 15/16 read the same as older ones. Names only added by the candidate do not move an
existing ID; they are reported and keep the class code-only.

Signer certificates are read from the APK Signature Scheme v3 / v2 block (sha256 of each signer's first DER
certificate); this is identity, not verification. A shell unit's candidate must carry the same certificate as the
APK in service, or the package manager drops the package at the next boot scan.

    python3 apkdiff.py --golden GOLDEN.apk --candidate CANDIDATE.apk [--json]
"""

from __future__ import annotations

import argparse
import hashlib
import json
import struct
import sys
import zipfile
from typing import Dict, List, Optional, Tuple

SCHEMA = "haipro.shell-apkdiff/1"
CLASSES = ("code-only", "res-drift", "manifest")

RES_STRING_POOL_TYPE = 0x0001
RES_TABLE_TYPE = 0x0002
RES_TABLE_PACKAGE_TYPE = 0x0200
RES_TABLE_TYPE_TYPE = 0x0201
RES_TABLE_TYPE_SPEC_TYPE = 0x0202
UTF8_FLAG = 0x100
FLAG_SPARSE = 0x01
FLAG_OFFSET16 = 0x02
ENTRY_FLAG_COMPACT = 0x0008
NO_ENTRY = 0xFFFFFFFF
NO_ENTRY16 = 0xFFFF

APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
SIG_V2_ID = 0x7109871A
SIG_V3_ID = 0xF05368C0
SIG_V31_ID = 0x1B93AD61


class ApkDiffError(ValueError):
    """``code``: APK_UNREADABLE, ARSC_MALFORMED, SIG_BLOCK_MALFORMED."""

    def __init__(self, code: str, detail: str = "") -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.detail = detail


# ---------------------------------------------------------------- resources.arsc


def _u16(buf: bytes, off: int) -> int:
    return struct.unpack_from("<H", buf, off)[0]


def _u32(buf: bytes, off: int) -> int:
    return struct.unpack_from("<I", buf, off)[0]


def _check(cond: bool, detail: str) -> None:
    if not cond:
        raise ApkDiffError("ARSC_MALFORMED", detail)


def _pool_len8(buf: bytes, off: int) -> Tuple[int, int]:
    n = buf[off]
    if n & 0x80:
        return ((n & 0x7F) << 8) | buf[off + 1], off + 2
    return n, off + 1


def _pool_len16(buf: bytes, off: int) -> Tuple[int, int]:
    n = _u16(buf, off)
    if n & 0x8000:
        return ((n & 0x7FFF) << 16) | _u16(buf, off + 2), off + 4
    return n, off + 2


def parse_string_pool(buf: bytes, off: int) -> List[str]:
    """ResStringPool at ``off`` (chunk start) -> its strings (styles ignored)."""
    _check(off + 28 <= len(buf), "string pool header past end")
    ctype, hsize, csize = struct.unpack_from("<HHI", buf, off)
    _check(ctype == RES_STRING_POOL_TYPE and off + csize <= len(buf), "not a string pool")
    count, _styles, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", buf, off + 8)
    _check(off + hsize + 4 * count <= off + csize, "string index past chunk")
    utf8 = bool(flags & UTF8_FLAG)
    base = off + strings_start
    out: List[str] = []
    for i in range(count):
        p = base + _u32(buf, off + hsize + 4 * i)
        _check(p < off + csize, "string offset past chunk")
        if utf8:
            _, p = _pool_len8(buf, p)  # UTF-16 length
            n, p = _pool_len8(buf, p)  # UTF-8 byte length
            _check(p + n <= off + csize, "utf8 string past chunk")
            out.append(buf[p:p + n].decode("utf-8", errors="replace"))
        else:
            n, p = _pool_len16(buf, p)
            _check(p + 2 * n <= off + csize, "utf16 string past chunk")
            out.append(buf[p:p + 2 * n].decode("utf-16-le", errors="replace"))
    return out


def _type_entries(buf: bytes, off: int) -> List[Tuple[int, int]]:
    """ResTable_type chunk -> [(entry index, key string index)] of present entries."""
    _ctype, hsize, csize = struct.unpack_from("<HHI", buf, off)
    _check(off + 20 <= len(buf) and off + csize <= len(buf), "type chunk past end")
    flags = buf[off + 9]
    entry_count = _u32(buf, off + 12)
    entries_start = _u32(buf, off + 16)
    idx_base = off + hsize
    data = off + entries_start
    found: List[Tuple[int, int]] = []
    if flags & FLAG_SPARSE:
        for i in range(entry_count):
            idx, off4 = struct.unpack_from("<HH", buf, idx_base + 4 * i)
            found.append((idx, off4 * 4))
    elif flags & FLAG_OFFSET16:
        for i in range(entry_count):
            o = _u16(buf, idx_base + 2 * i)
            if o != NO_ENTRY16:
                found.append((i, o * 4))
    else:
        for i in range(entry_count):
            o = _u32(buf, idx_base + 4 * i)
            if o != NO_ENTRY:
                found.append((i, o))
    out: List[Tuple[int, int]] = []
    for idx, rel in found:
        p = data + rel
        _check(p + 8 <= off + csize, "entry past chunk")
        first, eflags = struct.unpack_from("<HH", buf, p)
        key = first if eflags & ENTRY_FLAG_COMPACT else _u32(buf, p + 4)
        out.append((idx, key))
    return out


def parse_arsc(buf: bytes) -> Dict[str, int]:
    """resources.arsc -> {"package:type/name": resource id} over every package, type and configuration."""
    try:
        return _parse_arsc(buf)
    except (struct.error, IndexError) as exc:
        raise ApkDiffError("ARSC_MALFORMED", str(exc)) from exc


def _parse_arsc(buf: bytes) -> Dict[str, int]:
    _check(len(buf) >= 12, "too short")
    ctype, hsize, csize = struct.unpack_from("<HHI", buf, 0)
    _check(ctype == RES_TABLE_TYPE and csize <= len(buf), "not a resource table")
    names: Dict[str, int] = {}
    off = hsize
    while off + 8 <= csize:
        t, h, size = struct.unpack_from("<HHI", buf, off)
        _check(size >= 8 and off + size <= csize, "chunk size")
        if t == RES_TABLE_PACKAGE_TYPE:
            _parse_package(buf, off, names)
        off += size
    return names


def _parse_package(buf: bytes, off: int, names: Dict[str, int]) -> None:
    _t, hsize, csize = struct.unpack_from("<HHI", buf, off)
    pkg_id = _u32(buf, off + 8)
    pkg_name = buf[off + 12:off + 12 + 256].decode("utf-16-le", errors="replace").split("\0", 1)[0]
    type_strings_off = _u32(buf, off + 268)
    key_strings_off = _u32(buf, off + 276)
    type_names = parse_string_pool(buf, off + type_strings_off) if type_strings_off else []
    key_names = parse_string_pool(buf, off + key_strings_off) if key_strings_off else []
    p = off + hsize
    end = off + csize
    while p + 8 <= end:
        t, _h, size = struct.unpack_from("<HHI", buf, p)
        _check(size >= 8 and p + size <= end, "package chunk size")
        if t == RES_TABLE_TYPE_TYPE:
            type_id = buf[p + 8]
            _check(1 <= type_id <= len(type_names), f"type id {type_id}")
            tname = type_names[type_id - 1]
            for idx, key in _type_entries(buf, p):
                _check(key < len(key_names), f"key index {key}")
                rid = (pkg_id << 24) | (type_id << 16) | idx
                names[f"{pkg_name}:{tname}/{key_names[key]}"] = rid
        p += size


# ---------------------------------------------------------------- signer certificates


def _lp(buf: bytes, off: int, end: int) -> Tuple[bytes, int]:
    """uint32 length-prefixed slice."""
    if off + 4 > end:
        raise ApkDiffError("SIG_BLOCK_MALFORMED", "length past end")
    n = _u32(buf, off)
    if off + 4 + n > end:
        raise ApkDiffError("SIG_BLOCK_MALFORMED", "slice past end")
    return buf[off + 4:off + 4 + n], off + 4 + n


def _signing_block(data: bytes) -> Dict[int, bytes]:
    eocd = data.rfind(b"PK\x05\x06", max(0, len(data) - 65557))
    if eocd < 0 or eocd + 22 > len(data):
        raise ApkDiffError("APK_UNREADABLE", "no end of central directory")
    cd_off = _u32(data, eocd + 16)
    if cd_off < 32 or cd_off > len(data) or data[cd_off - 16:cd_off] != APK_SIG_BLOCK_MAGIC:
        return {}
    size = struct.unpack_from("<Q", data, cd_off - 24)[0]
    start = cd_off - size - 8
    if start < 0:
        raise ApkDiffError("SIG_BLOCK_MALFORMED", "block size")
    p, end = start + 8, cd_off - 24
    pairs: Dict[int, bytes] = {}
    while p + 12 <= end:
        n = struct.unpack_from("<Q", data, p)[0]
        if n < 4 or p + 8 + n > end:
            raise ApkDiffError("SIG_BLOCK_MALFORMED", "pair size")
        pairs[_u32(data, p + 8)] = data[p + 12:p + 8 + n]
        p += 8 + n
    return pairs


def _first_certs(block: bytes) -> List[str]:
    """v2/v3 scheme block -> sha256 of every signer's first certificate."""
    signers, _ = _lp(block, 0, len(block))
    out: List[str] = []
    p = 0
    while p < len(signers):
        signer, p = _lp(signers, p, len(signers))
        signed_data, _ = _lp(signer, 0, len(signer))
        _digests, q = _lp(signed_data, 0, len(signed_data))
        certs, _ = _lp(signed_data, q, len(signed_data))
        if certs:
            cert, _ = _lp(certs, 0, len(certs))
            out.append(hashlib.sha256(cert).hexdigest())
    return out


def signer_certs(path: str) -> Dict[str, object]:
    """{"scheme": "v3"|"v2"|None, "certs": [sha256...]}. No v2/v3 block -> scheme None (v1-only or unsigned)."""
    with open(path, "rb") as fh:
        data = fh.read()
    pairs = _signing_block(data)
    for scheme, block_id in (("v3.1", SIG_V31_ID), ("v3", SIG_V3_ID), ("v2", SIG_V2_ID)):
        if block_id in pairs:
            return {"scheme": scheme, "certs": _first_certs(pairs[block_id])}
    return {"scheme": None, "certs": []}


# ---------------------------------------------------------------- classification


def _read(zf: zipfile.ZipFile, name: str) -> Optional[bytes]:
    try:
        return zf.read(name)
    except KeyError:
        return None


def _sha(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def classify(golden: str, candidate: str, *, sample: int = 20) -> Dict[str, object]:
    """Candidate vs golden -> {"schema","class","reasons",...}; raises ApkDiffError for unreadable input."""
    try:
        gz, cz = zipfile.ZipFile(golden), zipfile.ZipFile(candidate)
    except (OSError, zipfile.BadZipFile) as exc:
        raise ApkDiffError("APK_UNREADABLE", str(exc)) from exc
    with gz, cz:
        g_manifest, c_manifest = _read(gz, "AndroidManifest.xml"), _read(cz, "AndroidManifest.xml")
        if g_manifest is None or c_manifest is None:
            raise ApkDiffError("APK_UNREADABLE", "AndroidManifest.xml missing")
        g_arsc, c_arsc = _read(gz, "resources.arsc"), _read(cz, "resources.arsc")
        g_dex = {i.filename: i.CRC for i in gz.infolist() if i.filename.endswith(".dex")}
        c_dex = {i.filename: i.CRC for i in cz.infolist() if i.filename.endswith(".dex")}
    g_names = parse_arsc(g_arsc) if g_arsc else {}
    c_names = parse_arsc(c_arsc) if c_arsc else {}
    moved = sorted(n for n in g_names if n in c_names and c_names[n] != g_names[n])
    removed = sorted(n for n in g_names if n not in c_names)
    added = sorted(n for n in c_names if n not in g_names)
    manifest_changed = g_manifest != c_manifest
    reasons: List[str] = []
    if manifest_changed:
        cls = "manifest"
        reasons.append("AndroidManifest.xml bytes differ")
    elif moved or removed:
        cls = "res-drift"
        reasons.append(f"{len(moved)} resource IDs moved, {len(removed)} resource names removed")
    else:
        cls = "code-only"
        reasons.append("manifest equal; every golden resource name keeps its ID"
                       + (f" ({len(added)} names added)" if added else ""))
    golden_sha, candidate_sha = _sha(golden), _sha(candidate)
    return {
        "schema": SCHEMA,
        "class": cls,
        "reasons": reasons,
        "identical": golden_sha == candidate_sha,
        "goldenSha256": golden_sha,
        "candidateSha256": candidate_sha,
        "manifestChanged": manifest_changed,
        "dexChanged": g_dex != c_dex,
        "resources": {
            "golden": len(g_names),
            "candidate": len(c_names),
            "moved": len(moved),
            "removed": len(removed),
            "added": len(added),
            "movedSample": [{"name": n, "from": f"0x{g_names[n]:08x}", "to": f"0x{c_names[n]:08x}"}
                            for n in moved[:sample]],
            "removedSample": removed[:sample],
            "addedSample": added[:sample],
        },
    }


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Classify a shell-unit candidate APK against its golden copy.")
    parser.add_argument("--golden", required=True)
    parser.add_argument("--candidate", required=True)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    try:
        report = classify(args.golden, args.candidate)
    except (ApkDiffError, OSError) as exc:
        code = getattr(exc, "code", "APK_UNREADABLE")
        print(json.dumps({"ok": False, "code": code, "detail": str(exc)}) if args.json else f"error: {exc}",
              file=sys.stdout if args.json else sys.stderr)
        return 2
    if args.json:
        print(json.dumps({"ok": True, **report}, sort_keys=True))
    else:
        print(f"{report['class']}: " + "; ".join(report["reasons"]))  # type: ignore[arg-type]
    return 0


if __name__ == "__main__":
    sys.exit(main())
