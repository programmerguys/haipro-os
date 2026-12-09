# SPDX-License-Identifier: Apache-2.0
"""PR A4: flavors/haipro/liveos/shell/apkdiff.py — classification (code-only / res-drift / manifest), the
resources.arsc reader (UTF-8 / UTF-16 pools, dense, sparse, offset16 and compact entries) and the v2/v3 signer
certificate reader. Fixtures are written byte by byte here, the way aapt2 lays them out."""

from __future__ import annotations

import hashlib
import io
import json
import pathlib
import struct
import sys
import tempfile
import unittest
import zipfile
from contextlib import redirect_stdout

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HAIPRO))
from liveos.shell import apkdiff  # noqa: E402


# ---------------------------------------------------------------- arsc writer


def _pad4(b: bytes) -> bytes:
    return b + b"\0" * (-len(b) % 4)


def string_pool(strings, utf8=True) -> bytes:
    data = b""
    offsets = []
    for s in strings:
        offsets.append(len(data))
        if utf8:
            enc = s.encode("utf-8")
            u16 = len(s)
            ln = (bytes([u16]) if u16 < 0x80 else bytes([0x80 | (u16 >> 8), u16 & 0xFF]))
            ln += (bytes([len(enc)]) if len(enc) < 0x80 else bytes([0x80 | (len(enc) >> 8), len(enc) & 0xFF]))
            data += ln + enc + b"\0"
        else:
            enc = s.encode("utf-16-le")
            data += struct.pack("<H", len(s)) + enc + b"\0\0"
    data = _pad4(data)
    header_size = 28
    strings_start = header_size + 4 * len(strings)
    body = b"".join(struct.pack("<I", o) for o in offsets) + data
    flags = apkdiff.UTF8_FLAG if utf8 else 0
    size = header_size + len(body)
    return struct.pack("<HHIIIIII", apkdiff.RES_STRING_POOL_TYPE, header_size, size, len(strings), 0, flags,
                       strings_start, 0) + body


def type_chunk(type_id, entries, mode="dense", entry_count=None, compact=False) -> bytes:
    """entries: {entry_index: key_index}."""
    count = entry_count if entry_count is not None else (max(entries) + 1 if entries else 0)
    blobs, offs = b"", {}
    for idx in sorted(entries):
        offs[idx] = len(blobs)
        if compact:
            blobs += struct.pack("<HHI", entries[idx], apkdiff.ENTRY_FLAG_COMPACT | (0x10 << 8), 0)
        else:
            blobs += struct.pack("<HHI", 8, 0, entries[idx]) + struct.pack("<HBBI", 8, 0, 0x10, 0)
    if mode == "sparse":
        index = b"".join(struct.pack("<HH", i, offs[i] // 4) for i in sorted(entries))
        n, flags = len(entries), apkdiff.FLAG_SPARSE
    elif mode == "offset16":
        index = b"".join(struct.pack("<H", offs[i] // 4 if i in offs else 0xFFFF) for i in range(count))
        n, flags = count, apkdiff.FLAG_OFFSET16
    else:
        index = b"".join(struct.pack("<I", offs.get(i, 0xFFFFFFFF)) for i in range(count))
        n, flags = count, 0
    index = _pad4(index)
    config = struct.pack("<I", 64) + b"\0" * 60
    header_size = 20 + len(config)
    entries_start = header_size + len(index)
    size = entries_start + len(blobs)
    return struct.pack("<HHIBBHII", apkdiff.RES_TABLE_TYPE_TYPE, header_size, size, type_id, flags, 0, n,
                       entries_start) + config + index + blobs


def package_chunk(pkg_id, name, types, keys, type_chunks, utf8=True) -> bytes:
    header_size = 288
    tpool = string_pool(types, utf8)
    kpool = string_pool(keys, utf8)
    name16 = name.encode("utf-16-le")[:254].ljust(256, b"\0")
    body = tpool + kpool + b"".join(type_chunks)
    size = header_size + len(body)
    header = struct.pack("<HHII", apkdiff.RES_TABLE_PACKAGE_TYPE, header_size, size, pkg_id) + name16
    header += struct.pack("<IIIII", header_size, len(types), header_size + len(tpool), len(keys), 0)
    assert len(header) == header_size
    return header + body


def arsc(resources, *, mode="dense", utf8=True, compact=False, pkg="com.android.systemui", extra_config=False):
    """resources: {"type/name": id} for package 0x7f."""
    types = sorted({k.split("/")[0] for k in resources}, key=lambda t: min(v >> 16 & 0xFF for k, v in resources.items()
                                                                            if k.startswith(t + "/")))
    by_type = {}
    for full, rid in resources.items():
        by_type.setdefault((rid >> 16) & 0xFF, {})[rid & 0xFFFF] = full.split("/", 1)[1]
    type_names = [None] * max(by_type)
    for full, rid in resources.items():
        type_names[((rid >> 16) & 0xFF) - 1] = full.split("/")[0]
    type_names = [t or f"unused{i}" for i, t in enumerate(type_names)]
    keys = sorted({k.split("/", 1)[1] for k in resources})
    chunks = []
    for tid, ents in sorted(by_type.items()):
        mapping = {idx: keys.index(name) for idx, name in ents.items()}
        chunks.append(type_chunk(tid, mapping, mode, compact=compact))
        if extra_config:  # a second configuration with only the first entry
            first = min(mapping)
            chunks.append(type_chunk(tid, {first: mapping[first]}, mode, entry_count=max(mapping) + 1,
                                     compact=compact))
    pkgc = package_chunk(0x7F, pkg, type_names, keys, chunks, utf8)
    gpool = string_pool(["res/x.xml"], utf8)
    body = gpool + pkgc
    return struct.pack("<HHII", apkdiff.RES_TABLE_TYPE, 12, 12 + len(body), 1) + body


BASE = {"string/island_title": 0x7F010000, "string/lock_hint": 0x7F010001, "drawable/ic_island": 0x7F020000,
        "layout/island_view": 0x7F030000}


def write_apk(path, *, manifest=b"<manifest v1>", resources=BASE, dex=b"dex\n035\0code-a", mode="dense",
              comment=b"", extra=None, utf8=True, compact=False):
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", manifest)
        if resources is not None:
            z.writestr("resources.arsc", arsc(resources, mode=mode, utf8=utf8, compact=compact, extra_config=True))
        z.writestr("classes.dex", dex)
        for name, data in (extra or {}).items():
            z.writestr(name, data)
        z.comment = comment
    return path


# ---------------------------------------------------------------- v2/v3 signing block writer


def lp(b: bytes) -> bytes:
    return struct.pack("<I", len(b)) + b


def sign_block(apk: pathlib.Path, certs, scheme_id=apkdiff.SIG_V3_ID) -> None:
    """Inserts an APK Signing Block holding one signer with ``certs`` before the central directory."""
    data = apk.read_bytes()
    eocd = data.rfind(b"PK\x05\x06")
    cd_off = struct.unpack_from("<I", data, eocd + 16)[0]
    signed_data = lp(lp(b"")) + lp(b"".join(lp(c) for c in certs)) + lp(b"")  # digests, certificates, attrs
    signer = lp(signed_data) + lp(b"") + lp(b"pubkey")
    value = lp(lp(signer))
    pair = struct.pack("<QI", 4 + len(value), scheme_id) + value
    size = len(pair) + 8 + 16
    block = struct.pack("<Q", size) + pair + struct.pack("<Q", size) + apkdiff.APK_SIG_BLOCK_MAGIC
    new = data[:cd_off] + block + data[cd_off:eocd]
    eocd_rec = bytearray(data[eocd:])
    struct.pack_into("<I", eocd_rec, 16, cd_off + len(block))
    apk.write_bytes(new + bytes(eocd_rec))


class ArscTest(unittest.TestCase):
    def check(self, **kw):
        names = apkdiff.parse_arsc(arsc(BASE, **kw))
        self.assertEqual(names, {f"com.android.systemui:{k}": v for k, v in BASE.items()})

    def test_dense_utf8(self):
        self.check()

    def test_utf16_pools(self):
        self.check(utf8=False)

    def test_sparse_entries(self):
        self.check(mode="sparse")

    def test_offset16_entries(self):
        self.check(mode="offset16")

    def test_compact_entries(self):
        self.check(compact=True)
        self.check(compact=True, mode="offset16")

    def test_holes_and_second_configuration(self):
        res = {"string/a": 0x7F010000, "string/c": 0x7F010002, "id/x": 0x7F020005}
        for mode in ("dense", "sparse", "offset16"):
            names = apkdiff.parse_arsc(arsc(res, mode=mode, extra_config=True))
            self.assertEqual(names, {f"com.android.systemui:{k}": v for k, v in res.items()}, mode)

    def test_long_strings_use_two_byte_lengths(self):
        res = {"string/" + "n" * 200: 0x7F010000}
        for utf8 in (True, False):
            self.assertEqual(list(apkdiff.parse_arsc(arsc(res, utf8=utf8)).values()), [0x7F010000])

    def test_malformed_tables_raise_a_coded_error(self):
        good = arsc(BASE)
        pkg = good.index(struct.pack("<H", apkdiff.RES_TABLE_PACKAGE_TYPE) + struct.pack("<H", 288))
        key_pool_ref = pkg + 276  # keyStrings offset pointing past the package
        type_ref = good.rindex(struct.pack("<H", apkdiff.RES_TABLE_TYPE_TYPE))
        for bad in (b"", b"\x02\x00\x0c\x00", good[:40], b"\x01\x00" + good[2:],
                    good[:key_pool_ref] + b"\xff\xff\x00\x00" + good[key_pool_ref + 4:],
                    good[:type_ref + 8] + b"\x7f" + good[type_ref + 9:],  # type id with no type name
                    good[:-6]):
            with self.assertRaises(apkdiff.ApkDiffError) as ctx:
                apkdiff.parse_arsc(bad)
            self.assertEqual(ctx.exception.code, "ARSC_MALFORMED")


class ClassifyTest(unittest.TestCase):
    def setUp(self):
        self._d = tempfile.TemporaryDirectory()
        self.d = pathlib.Path(self._d.name)
        self.golden = write_apk(self.d / "golden.apk")

    def tearDown(self):
        self._d.cleanup()

    def classify(self, **kw):
        return apkdiff.classify(str(self.golden), str(write_apk(self.d / "cand.apk", **kw)))

    def test_identical(self):
        r = apkdiff.classify(str(self.golden), str(self.golden))
        self.assertEqual((r["class"], r["identical"], r["dexChanged"]), ("code-only", True, False))

    def test_code_only(self):
        r = self.classify(dex=b"dex\n035\0code-b", extra={"res/layout/island_view.xml": b"<new layout>"})
        self.assertEqual(r["class"], "code-only")
        self.assertTrue(r["dexChanged"])
        self.assertFalse(r["identical"])

    def test_added_names_stay_code_only(self):
        r = self.classify(resources={**BASE, "string/new_label": 0x7F010002})
        self.assertEqual(r["class"], "code-only")
        self.assertEqual(r["resources"]["added"], 1)
        self.assertIn("1 names added", r["reasons"][0])

    def test_moved_id_is_res_drift(self):
        moved = dict(BASE, **{"string/island_title": 0x7F010001, "string/lock_hint": 0x7F010000})
        r = self.classify(resources=moved)
        self.assertEqual(r["class"], "res-drift")
        self.assertEqual(r["resources"]["moved"], 2)
        self.assertEqual(r["resources"]["movedSample"][0]["from"], "0x7f010000")

    def test_removed_name_is_res_drift(self):
        r = self.classify(resources={k: v for k, v in BASE.items() if k != "drawable/ic_island"})
        self.assertEqual((r["class"], r["resources"]["removed"]), ("res-drift", 1))

    def test_same_names_in_sparse_layout_are_code_only(self):
        self.assertEqual(self.classify(mode="sparse")["class"], "code-only")

    def test_manifest_wins_over_everything(self):
        r = self.classify(manifest=b"<manifest v2>", resources={"string/other": 0x7F010000})
        self.assertEqual(r["class"], "manifest")
        self.assertTrue(r["manifestChanged"])

    def test_no_resources_table_on_both_sides(self):
        self.golden = write_apk(self.d / "golden.apk", resources=None)
        self.assertEqual(self.classify(resources=None)["class"], "code-only")

    def test_unreadable_inputs(self):
        (self.d / "junk.apk").write_bytes(b"not a zip")
        with self.assertRaises(apkdiff.ApkDiffError) as ctx:
            apkdiff.classify(str(self.golden), str(self.d / "junk.apk"))
        self.assertEqual(ctx.exception.code, "APK_UNREADABLE")
        with zipfile.ZipFile(self.d / "nomanifest.apk", "w") as z:
            z.writestr("classes.dex", b"x")
        with self.assertRaises(apkdiff.ApkDiffError):
            apkdiff.classify(str(self.golden), str(self.d / "nomanifest.apk"))

    def test_cli_json(self):
        cand = write_apk(self.d / "c.apk", manifest=b"<m2>")
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = apkdiff.main(["--golden", str(self.golden), "--candidate", str(cand), "--json"])
        self.assertEqual(rc, 0)
        out = json.loads(buf.getvalue())
        self.assertEqual((out["ok"], out["class"], out["schema"]), (True, "manifest", apkdiff.SCHEMA))
        (self.d / "bad.apk").write_bytes(b"x")
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = apkdiff.main(["--golden", str(self.golden), "--candidate", str(self.d / "bad.apk"), "--json"])
        self.assertEqual((rc, json.loads(buf.getvalue())["code"]), (2, "APK_UNREADABLE"))


class SignerTest(unittest.TestCase):
    def setUp(self):
        self._d = tempfile.TemporaryDirectory()
        self.d = pathlib.Path(self._d.name)

    def tearDown(self):
        self._d.cleanup()

    def test_v3_and_v2_first_certificate(self):
        for scheme_id, name in ((apkdiff.SIG_V3_ID, "v3"), (apkdiff.SIG_V2_ID, "v2"), (apkdiff.SIG_V31_ID, "v3.1")):
            apk = write_apk(self.d / f"{name}.apk")
            sign_block(apk, [b"CERT-platform", b"CERT-intermediate"], scheme_id)
            info = apkdiff.signer_certs(str(apk))
            self.assertEqual(info, {"scheme": name, "certs": [hashlib.sha256(b"CERT-platform").hexdigest()]})
            with zipfile.ZipFile(apk) as z:  # still a valid zip after the block went in
                self.assertEqual(z.read("classes.dex")[:3], b"dex")

    def test_unsigned_has_no_scheme(self):
        apk = write_apk(self.d / "u.apk")
        self.assertEqual(apkdiff.signer_certs(str(apk)), {"scheme": None, "certs": []})

    def test_malformed_block(self):
        apk = write_apk(self.d / "m.apk")
        sign_block(apk, [b"C"])
        data = bytearray(apk.read_bytes())
        i = data.find(apkdiff.APK_SIG_BLOCK_MAGIC)
        struct.pack_into("<Q", data, i - 8, 10 ** 9)  # absurd block size
        apk.write_bytes(bytes(data))
        with self.assertRaises(apkdiff.ApkDiffError):
            apkdiff.signer_certs(str(apk))

    def test_not_a_zip(self):
        (self.d / "n.apk").write_bytes(b"\0" * 64)
        with self.assertRaises(apkdiff.ApkDiffError) as ctx:
            apkdiff.signer_certs(str(self.d / "n.apk"))
        self.assertEqual(ctx.exception.code, "APK_UNREADABLE")


if __name__ == "__main__":
    unittest.main()
