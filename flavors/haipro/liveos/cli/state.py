# SPDX-License-Identifier: Apache-2.0
"""`haipro live state` — read TakuAgent's externalized state on a device or from a file, and compare two dumps.

    haipro live state dump [--serial S] [--package org.agentos.agent] [--out dump.json]
    haipro live state dump --file agent.kv [--file state.kv ...] [--out dump.json]
    haipro live state diff BEFORE.json AFTER.json [--all]

``dump`` reads the store files themselves (``files/live_state/agent.kv`` and ``files/hot_cut/state.kv``) with a root
shell, so it works while the app is dead, between a ``kill -9`` and the relaunch, and it decodes them here: HCS1
records (``"HCS1" · u32 used · {u32 crc · u16 keyLen · i32 valueLen · key · value}``, little-endian, torn tail
dropped) and the StateCells value envelope (``0xC1 · u16 version · u32 epoch · u48 written-at ms · payload``; a value
without it is version 0). Cell metadata (type, whether it takes part in the equivalence check) comes from
``spec/live-state/cells.json``.

``diff`` is the equivalence check of spec §3.7: every cell whose row says ``compare`` must have the same version and
the same value in both dumps (write times and epochs are ignored: a restored value is written again by the new
generation). Exit status 0 when equivalent, 1 when not, 2 on bad input.
"""

from __future__ import annotations

import argparse
import base64
import binascii
import json
import pathlib
import re
import struct
import sys
import zlib
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

from . import _adb

SCHEMA = "haipro.live-state.dump/1"
DEFAULT_PACKAGE = "org.agentos.agent"
STORE_FILES = ("live_state/agent.kv", "hot_cut/state.kv")
MAGIC = 0x31534348
HEADER = 8
RECORD_HEADER = 10
MAX_KEY_BYTES = 256
MAX_VALUE_BYTES = 16 * 1024
ENVELOPE_MAGIC = 0xC1
ENVELOPE_HEADER = 13
_PACKAGE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+")
REPO_ROOT = pathlib.Path(__file__).resolve().parents[4]
CELLS_JSON = REPO_ROOT / "spec" / "live-state" / "cells.json"


class StateError(Exception):
    def __init__(self, code: str, detail: str = "") -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code


# ---------------------------------------------------------------------------------------------------- decoding


def decode_hcs1(data: bytes) -> Tuple[Dict[str, bytes], Dict[str, int]]:
    """Live key → value of an HCS1 log, last write wins; plus ``usedBytes`` and ``dropped`` (torn records)."""
    values: Dict[str, bytes] = {}
    if len(data) < HEADER or struct.unpack_from("<I", data, 0)[0] != MAGIC:
        return values, {"usedBytes": HEADER, "dropped": 0}
    declared = struct.unpack_from("<I", data, 4)[0]
    if declared < HEADER or declared > len(data):
        return values, {"usedBytes": HEADER, "dropped": 1}
    pos, dropped = HEADER, 0
    while pos < declared:
        if pos + RECORD_HEADER > declared:
            dropped += 1
            break
        crc, key_len, value_len = struct.unpack_from("<IHi", data, pos)
        if key_len == 0 or key_len > MAX_KEY_BYTES or value_len < -1 or value_len > MAX_VALUE_BYTES:
            dropped += 1
            break
        end = pos + RECORD_HEADER + key_len + max(value_len, 0)
        if end > declared or (zlib.crc32(data[pos + 4:end]) & 0xFFFFFFFF) != crc:
            dropped += 1
            break
        key = data[pos + RECORD_HEADER:pos + RECORD_HEADER + key_len].decode("utf-8", "replace")
        if value_len < 0:
            values.pop(key, None)
        else:
            values[key] = data[pos + RECORD_HEADER + key_len:end]
        pos = end
    return values, {"usedBytes": pos, "dropped": dropped}


def decode_envelope(value: bytes) -> Optional[Dict[str, Any]]:
    """``{version, epoch, writtenAt, payload, legacy}``; None for a torn envelope."""
    if not value or value[0] != ENVELOPE_MAGIC:
        return {"version": 0, "epoch": 0, "writtenAt": 0, "payload": value, "legacy": True}
    if len(value) < ENVELOPE_HEADER:
        return None
    version = struct.unpack_from("<H", value, 1)[0]
    epoch = struct.unpack_from("<I", value, 3)[0]
    written_at = int.from_bytes(value[7:13], "little")
    return {"version": version, "epoch": epoch, "writtenAt": written_at, "payload": value[ENVELOPE_HEADER:], "legacy": False}


def _payload_value(payload: bytes) -> Any:
    """Decoded JSON when the payload is JSON, the text otherwise, base64 for bytes that are not UTF-8."""
    try:
        text = payload.decode("utf-8")
    except UnicodeDecodeError:
        return {"base64": base64.b64encode(payload).decode("ascii")}
    try:
        return json.loads(text)
    except ValueError:
        return text


# ---------------------------------------------------------------------------------------------------- cell table


def load_cells(path: pathlib.Path = CELLS_JSON) -> List[Dict[str, Any]]:
    return json.loads(path.read_text(encoding="utf-8"))["cells"]


def _pattern(key: str) -> "re.Pattern[str]":
    parts = re.split(r"(<[^>]+>)", key)
    parts = [p for p in parts if p]
    out = []
    for i, part in enumerate(parts):
        if part.startswith("<"):
            out.append(".+" if i == len(parts) - 1 else "[^/]+")
        else:
            out.append(re.escape(part))
    return re.compile("".join(out))


def match_cell(cells: Sequence[Dict[str, Any]], file: str, key: str) -> Optional[Dict[str, Any]]:
    if key.startswith("quarantine/"):
        return None
    for cell in cells:
        if cell["file"] == file and _pattern(cell["key"]).fullmatch(key):
            return cell
    return None


def build_dump(files: Dict[str, bytes], source: str, cells: Optional[Sequence[Dict[str, Any]]] = None) -> Dict[str, Any]:
    """The dump document for store file name → raw bytes."""
    table = load_cells() if cells is None else cells
    out: Dict[str, Any] = {"schema": SCHEMA, "unit": "taku-agent", "source": source, "files": {}, "cells": {}}
    for name, data in files.items():
        values, info = decode_hcs1(data)
        out["files"][name] = {"bytes": len(data), **info, "keys": len(values)}
        for key, raw in values.items():
            row = match_cell(table, name, key)
            env = decode_envelope(raw) if name == "live_state/agent.kv" else {"version": 0, "epoch": 0, "writtenAt": 0, "payload": raw, "legacy": True}
            entry: Dict[str, Any] = {"file": name, "type": row["type"] if row else None,
                                     "compare": bool(row["compare"]) if row else True}
            if key.startswith("quarantine/"):
                entry["parked"] = True
            if env is None:
                entry["torn"] = True
            else:
                entry.update(version=env["version"], epoch=env["epoch"], writtenAt=env["writtenAt"], value=_payload_value(env["payload"]))
            out["cells"][f"{name}:{key}" if name != "live_state/agent.kv" else key] = entry
    return out


# ---------------------------------------------------------------------------------------------------- device


def read_device_files(serial: Optional[str], package: str, *, runner=None) -> Dict[str, bytes]:
    """The store files as bytes (a missing file is skipped), read with one root shell each."""
    if not _PACKAGE.fullmatch(package):
        raise StateError("STATE_BAD_PACKAGE", package)
    kwargs = {} if runner is None else {"runner": runner}
    out: Dict[str, bytes] = {}
    for name in STORE_FILES:
        path = f"/data/data/{package}/files/{name}"
        proc = _adb.root_shell(serial, f"if [ -f {path} ]; then base64 {path}; else echo HAIPRO_STATE_MISSING; fi", check=True, **kwargs)
        text = (proc.stdout or "").strip()
        if text == "HAIPRO_STATE_MISSING":
            continue
        try:
            out[name] = base64.b64decode("".join(text.split()), validate=True)
        except (binascii.Error, ValueError) as exc:
            raise StateError("STATE_BAD_TRANSFER", name) from exc
    return out


# ---------------------------------------------------------------------------------------------------- diff


def diff_dumps(before: Dict[str, Any], after: Dict[str, Any], *, include_all: bool = False) -> Dict[str, List[str]]:
    """Keys that are equal, changed, only in before (lost), only in after (new); `compare: false` rows skipped."""
    result: Dict[str, List[str]] = {"same": [], "changed": [], "lost": [], "new": [], "skipped": []}
    a, b = before.get("cells", {}), after.get("cells", {})
    for key in sorted(set(a) | set(b)):
        x, y = a.get(key), b.get(key)
        compare = (x or y or {}).get("compare", True)
        if not compare and not include_all:
            result["skipped"].append(key)
        elif x is None:
            result["new"].append(key)
        elif y is None:
            result["lost"].append(key)
        elif (x.get("version"), x.get("value"), x.get("torn")) == (y.get("version"), y.get("value"), y.get("torn")):
            result["same"].append(key)
        else:
            result["changed"].append(key)
    return result


def equivalent(result: Dict[str, List[str]]) -> bool:
    return not (result["changed"] or result["lost"] or result["new"])


# ---------------------------------------------------------------------------------------------------- CLI


def _write(doc: Dict[str, Any], out: Optional[str]) -> None:
    text = json.dumps(doc, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    if out:
        pathlib.Path(out).write_text(text, encoding="utf-8")
    else:
        sys.stdout.write(text)


def main(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(prog="haipro live state", description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)
    dump = sub.add_parser("dump", help="decode the store files of a device (root) or local files")
    dump.add_argument("--serial")
    dump.add_argument("--package", default=DEFAULT_PACKAGE)
    dump.add_argument("--file", action="append", default=[], help="a local agent.kv / state.kv instead of a device")
    dump.add_argument("--out")
    diff = sub.add_parser("diff", help="spec 3.7 equivalence of two dumps (exit 1 when they differ)")
    diff.add_argument("before")
    diff.add_argument("after")
    diff.add_argument("--all", action="store_true", help="also compare rows marked compare:false")
    diff.add_argument("--json", action="store_true")
    args = parser.parse_args(list(argv))
    try:
        if args.command == "dump":
            if args.file:
                files = {}
                for f in args.file:
                    p = pathlib.Path(f)
                    files["hot_cut/state.kv" if p.parent.name == "hot_cut" or p.name == "state.kv" else "live_state/agent.kv"] = p.read_bytes()
                _write(build_dump(files, "file:" + ",".join(args.file)), args.out)
            else:
                serial = _adb.resolve_serial(args.serial)
                _write(build_dump(read_device_files(serial, args.package), f"adb:{serial}:{args.package}"), args.out)
            return 0
        before = json.loads(pathlib.Path(args.before).read_text(encoding="utf-8"))
        after = json.loads(pathlib.Path(args.after).read_text(encoding="utf-8"))
        if before.get("schema") != SCHEMA or after.get("schema") != SCHEMA:
            raise StateError("STATE_BAD_DUMP", "not a haipro.live-state.dump/1 document")
        result = diff_dumps(before, after, include_all=args.all)
        if args.json:
            _write({"equivalent": equivalent(result), **result}, None)
        else:
            for key in result["changed"]:
                print(f"~ {key}: {json.dumps(before['cells'][key].get('value'), ensure_ascii=False)} -> {json.dumps(after['cells'][key].get('value'), ensure_ascii=False)}")
            for key in result["lost"]:
                print(f"- {key}")
            for key in result["new"]:
                print(f"+ {key}")
            print(f"{len(result['same'])} same, {len(result['changed'])} changed, {len(result['lost'])} lost, {len(result['new'])} new, "
                  f"{len(result['skipped'])} skipped -> {'EQUIVALENT' if equivalent(result) else 'DIFFERENT'}")
        return 0 if equivalent(result) else 1
    except (StateError, _adb.AdbError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


__all__: Iterable[str] = ("decode_hcs1", "decode_envelope", "build_dump", "diff_dumps", "equivalent", "read_device_files", "main")
