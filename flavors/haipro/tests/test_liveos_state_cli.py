# SPDX-License-Identifier: Apache-2.0
"""PR B1: `haipro live state` (flavors/haipro/liveos/cli/state.py) — HCS1 + envelope decoding, the device read
through a root shell, and the spec §3.7 equivalence diff."""

from __future__ import annotations

import base64
import contextlib
import io
import json
import pathlib
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
from liveos.cli import _adb, state  # noqa: E402

GOLDEN = REPO_ROOT / "spec" / "live-state" / "fixtures" / "hcs1" / "interop.kv"


def record(key: str, value) -> bytes:
    k = key.encode()
    body = struct.pack("<Hi", len(k), -1 if value is None else len(value)) + k + (value or b"")
    return struct.pack("<I", zlib.crc32(body) & 0xFFFFFFFF) + body


def hcs1(*records: bytes, capacity: int = 256) -> bytes:
    data = b"".join(records)
    out = struct.pack("<II", 0x31534348, 8 + len(data)) + data
    return out + b"\0" * max(0, capacity - len(out))


def envelope(version: int, epoch: int, at: int, payload: bytes) -> bytes:
    return bytes([0xC1]) + struct.pack("<HI", version, epoch) + at.to_bytes(6, "little") + payload


class DecodeTest(unittest.TestCase):
    def test_the_golden_written_by_both_implementations(self):
        values, info = state.decode_hcs1(GOLDEN.read_bytes())
        self.assertEqual(info["dropped"], 0)
        self.assertEqual(values["draft/s1"].decode(), "\u00012\u0001hello world 你好")
        self.assertNotIn("scroll/v1", values, "the tombstone removed it")
        self.assertTrue(values["k/4"].startswith(b"value-39-"))
        env = state.decode_envelope(values["live_state/enveloped"])
        self.assertEqual((env["version"], env["epoch"], env["writtenAt"], env["legacy"]), (1, 7, 1733800000000, False))

    def test_a_torn_tail_is_dropped_and_the_records_before_it_kept(self):
        good = record("a", b"1")
        torn = bytearray(record("b", b"22"))
        torn[-1] ^= 0xFF
        values, info = state.decode_hcs1(hcs1(good, bytes(torn)))
        self.assertEqual(values, {"a": b"1"})
        self.assertEqual(info["dropped"], 1)

    def test_bad_headers(self):
        self.assertEqual(state.decode_hcs1(b"nope")[0], {})
        data = bytearray(hcs1(record("a", b"1")))
        struct.pack_into("<I", data, 4, 1 << 30)
        self.assertEqual(state.decode_hcs1(bytes(data)), ({}, {"usedBytes": 8, "dropped": 1}))

    def test_envelope(self):
        self.assertEqual(state.decode_envelope(b"bare")["version"], 0)
        self.assertIsNone(state.decode_envelope(bytes([0xC1, 1])))
        env = state.decode_envelope(envelope(513, 0xFFFFFFFE, (1 << 48) - 1, b"{}"))
        self.assertEqual((env["version"], env["epoch"], env["writtenAt"], env["payload"]), (513, 0xFFFFFFFE, (1 << 48) - 1, b"{}"))


def _dump(agent_records, hot_records=()):
    files = {"live_state/agent.kv": hcs1(*agent_records, capacity=4096)}
    if hot_records:
        files["hot_cut/state.kv"] = hcs1(*hot_records, capacity=4096)
    return state.build_dump(files, "test")


class DumpDiffTest(unittest.TestCase):
    def test_dump_names_cells_from_cells_json(self):
        doc = _dump([
            record("session/current", envelope(1, 9, 100, b'{"id":"thr_1"}')),
            record("composer/thr_1/focus", envelope(1, 9, 100, b'{"focused":true}')),
            record("liveos/restore", envelope(1, 9, 100, b'{"totalMs":3}')),
            record("quarantine/panel/x@3", envelope(3, 9, 100, b"{}")),
            record("torn/one", bytes([0xC1, 0])),
        ], [record("draft/thr_1", b"\x011\x01hi")])
        cells = doc["cells"]
        self.assertEqual(doc["schema"], state.SCHEMA)
        self.assertEqual(cells["session/current"]["type"], "session.current")
        self.assertEqual(cells["session/current"]["value"], {"id": "thr_1"})
        self.assertEqual(cells["composer/thr_1/focus"]["type"], "composer.focus")
        self.assertFalse(cells["liveos/restore"]["compare"], "the restore report is diagnostics")
        self.assertTrue(cells["quarantine/panel/x@3"]["parked"])
        self.assertTrue(cells["torn/one"]["torn"])
        self.assertEqual(cells["hot_cut/state.kv:draft/thr_1"]["type"], "draft")
        self.assertEqual(cells["hot_cut/state.kv:draft/thr_1"]["value"], "\x011\x01hi")

    def test_diff_ignores_write_times_and_diagnostics(self):
        before = _dump([record("session/current", envelope(1, 1, 100, b'{"id":"a"}')),
                        record("liveos/restore", envelope(1, 1, 100, b'{"totalMs":3}'))])
        after = _dump([record("session/current", envelope(1, 2, 999, b'{"id":"a"}')),
                       record("liveos/restore", envelope(1, 2, 999, b'{"totalMs":5}'))])
        result = state.diff_dumps(before, after)
        self.assertTrue(state.equivalent(result))
        self.assertEqual(result["skipped"], ["liveos/restore"])
        self.assertFalse(state.equivalent(state.diff_dumps(before, after, include_all=True)))

    def test_diff_finds_changed_lost_and_new_cells(self):
        before = _dump([record("session/current", envelope(1, 1, 1, b'{"id":"a"}')), record("panel/h", envelope(1, 1, 1, b'{"open":["sidebar"]}'))])
        after = _dump([record("session/current", envelope(1, 1, 1, b'{"id":"b"}')), record("nav/route", envelope(1, 1, 1, b'{"stack":[]}'))])
        result = state.diff_dumps(before, after)
        self.assertEqual((result["changed"], result["lost"], result["new"]), (["session/current"], ["panel/h"], ["nav/route"]))
        self.assertFalse(state.equivalent(result))
        same_value_new_version = _dump([record("session/current", envelope(2, 1, 1, b'{"id":"a"}')), record("panel/h", envelope(1, 1, 1, b'{"open":["sidebar"]}'))])
        self.assertEqual(state.diff_dumps(before, same_value_new_version)["changed"], ["session/current"], "a version change is a change")

    def test_cli_diff_exit_codes(self):
        with tempfile.TemporaryDirectory() as tmp:
            a, b = pathlib.Path(tmp, "a.json"), pathlib.Path(tmp, "b.json")
            a.write_text(json.dumps(_dump([record("session/current", envelope(1, 1, 1, b'{"id":"a"}'))])))
            b.write_text(json.dumps(_dump([record("session/current", envelope(1, 1, 5, b'{"id":"a"}'))])))
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(state.main(["diff", str(a), str(b)]), 0)
            self.assertIn("EQUIVALENT", out.getvalue())
            b.write_text(json.dumps(_dump([])))
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(state.main(["diff", str(a), str(b)]), 1)
            self.assertIn("- session/current", out.getvalue())
            b.write_text("{}")
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(state.main(["diff", str(a), str(b)]), 2)

    def test_cli_dump_of_local_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = pathlib.Path(tmp, "dump.json")
            self.assertEqual(state.main(["dump", "--file", str(GOLDEN), "--out", str(out)]), 0)
            doc = json.loads(out.read_text())
            self.assertIn("draft/s1", doc["cells"])

    def test_haipro_live_routes_to_the_tool(self):
        self.assertIn("state", haipro_hot.live_tools(REPO_ROOT))


class DeviceReadTest(unittest.TestCase):
    def test_reads_both_store_files_with_a_root_shell(self):
        agent = hcs1(record("session/current", envelope(1, 1, 1, b'{"id":"a"}')))
        seen = []

        def runner(cmd, **kwargs):
            seen.append(cmd[-1])
            if "live_state/agent.kv" in cmd[-1]:
                text = base64.encodebytes(agent).decode()
            else:
                text = "HAIPRO_STATE_MISSING\n"
            return subprocess.CompletedProcess(cmd, 0, text, "")

        files = state.read_device_files("SER", "org.agentos.agent", runner=runner)
        self.assertEqual(files, {"live_state/agent.kv": agent})
        self.assertEqual(len(seen), 2)
        self.assertTrue(all(s.startswith(_adb.ROOT_SH_C) and "/data/data/org.agentos.agent/files/" in s for s in seen))

    def test_refuses_a_package_name_that_is_not_one(self):
        with self.assertRaises(state.StateError):
            state.read_device_files("SER", "org.agentos.agent; rm -rf /", runner=lambda *a, **k: None)

    def test_a_garbled_transfer_is_an_error(self):
        runner = lambda cmd, **kwargs: subprocess.CompletedProcess(cmd, 0, "not base64 !!", "")
        with self.assertRaises(state.StateError):
            state.read_device_files("SER", "org.agentos.agent", runner=runner)


if __name__ == "__main__":
    unittest.main()
