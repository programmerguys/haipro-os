# SPDX-License-Identifier: Apache-2.0
"""`haipro fusion feed …`: read, follow and poke the phone's Fusion snapshot (`haipro.fusion-feed/1`) from the Mac.

    haipro fusion feed dump [--status] [--serial S] [--broker-jar JAR]
    haipro fusion feed watch [--after-seq N] [--wait-ms MS] [--count N] [--serial S]
    haipro fusion feed inject TASK.json|'{json}' [--serial S]
    haipro fusion feed check-fixtures [--schema FILE] [--fixtures DIR]

* ``dump`` reads the delivered file ``/data/user/0/org.agentos.agent/files/fusion/feed.json`` through a root shell;
  ``--status`` asks the broker instead (``fusion/status``, the same snapshot FusionFeed holds in memory).
* ``watch`` long-polls ``fusion/status`` (``afterSeq``, ``waitMs`` ≤ 25000) and prints one line per new snapshot.
  A reader keeps only a seq newer than the one it holds; when ``boot`` changes (broker restarted) it drops its seq
  and re-aligns, and says so.
* ``inject`` calls ``fusion/task/inject`` (FM-1). Until that group is in the broker jar the answer is
  ``FUSION_GROUP_UNAVAILABLE``, printed as a clean refusal.
* ``check-fixtures`` is offline: every ``spec/fusion/fixtures/feed/valid-*.json`` must satisfy
  ``spec/fusion/feed.schema.json`` and every ``invalid-*.json`` must not (``npm run check:fusion``). A
  ``lenient-*.json`` must not either: it is what a newer writer may send (extra keys), which no writer here may
  produce but every reader (Home's FusionSnapshot, ``src/fusion/feed.ts``) must still accept.

Broker calls use the same transport as ``haipro live policybus``: a root shell runs
``app_process … org.agentos.lab.LivePolicyActions$Client <base64 request>`` with the running broker's own jar,
which sends ``{"op":"haipro", …}`` to the ``taku-agent-native`` socket (a shell-uid caller is refused the ``haipro``
op, so ``adb forward`` cannot be used). Exit codes: 0 ok, 1 refused / check failed, 2 usage, adb or device trouble.
"""

from __future__ import annotations

import argparse
import base64
import json
import pathlib
import re
import shlex
import subprocess
import sys
from typing import Any, Callable, Dict, List, Optional, Sequence

_HAIPRO = pathlib.Path(__file__).resolve().parents[2]
if str(_HAIPRO) not in sys.path:
    sys.path.insert(0, str(_HAIPRO))
from liveos.cli import _adb  # noqa: E402

Runner = Callable[..., subprocess.CompletedProcess]

REPO_ROOT = _HAIPRO.parents[1]
SCHEMA_FILE = REPO_ROOT / "spec" / "fusion" / "feed.schema.json"
FIXTURES_DIR = REPO_ROOT / "spec" / "fusion" / "fixtures" / "feed"
SCHEMA = "haipro.fusion-feed/1"
FEED_FILE = "/data/user/0/org.agentos.agent/files/fusion/feed.json"
DEFAULT_BROKER_JAR = "/system_ext/framework/agentos-task-broker.jar"
CLIENT_CLASS = "org.agentos.lab.LivePolicyActions$Client"
MAX_WAIT_MS = 25_000
GROUP_UNAVAILABLE = "FUSION_GROUP_UNAVAILABLE"


# ---- a stdlib validator for the draft 2020-12 subset spec/fusion/feed.schema.json uses -----------------------------

_TYPES: Dict[str, Callable[[Any], bool]] = {
    "object": lambda v: isinstance(v, dict),
    "array": lambda v: isinstance(v, list),
    "string": lambda v: isinstance(v, str),
    "integer": lambda v: isinstance(v, int) and not isinstance(v, bool),
    "number": lambda v: isinstance(v, (int, float)) and not isinstance(v, bool),
    "boolean": lambda v: isinstance(v, bool),
    "null": lambda v: v is None,
}


def _same(a: Any, b: Any) -> bool:
    if isinstance(a, bool) or isinstance(b, bool):
        return type(a) is type(b) and a == b
    return a == b


def validate(value: Any, schema: Dict[str, Any], root: Optional[Dict[str, Any]] = None, path: str = "$") -> List[str]:
    """Problems of ``value`` against ``schema`` (empty when valid). Supports type (one or a list), const, enum,
    required, properties, additionalProperties (false or a schema), items, $ref (#/$defs/…), minimum, maximum,
    minLength, maxLength, minItems, maxItems. Unknown keywords (title, description, $id…) are ignored."""
    root = schema if root is None else root
    if "$ref" in schema:
        ref = schema["$ref"]
        if not ref.startswith("#/"):
            return [f"{path}: unsupported $ref {ref}"]
        target: Any = root
        for part in ref[2:].split("/"):
            target = target[part]
        return validate(value, target, root, path)
    problems: List[str] = []
    if "type" in schema:
        types = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        if not any(_TYPES[t](value) for t in types):
            return [f"{path}: expected {'|'.join(types)}"]
    if "const" in schema and not _same(value, schema["const"]):
        problems.append(f"{path}: must be {schema['const']!r}")
    if "enum" in schema and not any(_same(value, e) for e in schema["enum"]):
        problems.append(f"{path}: not one of {schema['enum']}")
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        if "minimum" in schema and value < schema["minimum"]:
            problems.append(f"{path}: below {schema['minimum']}")
        if "maximum" in schema and value > schema["maximum"]:
            problems.append(f"{path}: above {schema['maximum']}")
    if isinstance(value, str):
        if "minLength" in schema and len(value) < schema["minLength"]:
            problems.append(f"{path}: shorter than {schema['minLength']}")
        if "maxLength" in schema and len(value) > schema["maxLength"]:
            problems.append(f"{path}: longer than {schema['maxLength']}")
    if isinstance(value, list):
        if "minItems" in schema and len(value) < schema["minItems"]:
            problems.append(f"{path}: fewer than {schema['minItems']} items")
        if "maxItems" in schema and len(value) > schema["maxItems"]:
            problems.append(f"{path}: more than {schema['maxItems']} items")
        if isinstance(schema.get("items"), dict):
            for i, item in enumerate(value):
                problems.extend(validate(item, schema["items"], root, f"{path}[{i}]"))
    if isinstance(value, dict):
        for key in schema.get("required", []):
            if key not in value:
                problems.append(f"{path}: missing {key}")
        properties = schema.get("properties", {})
        extra = schema.get("additionalProperties", True)
        for key, item in value.items():
            if key in properties:
                problems.extend(validate(item, properties[key], root, f"{path}.{key}"))
            elif extra is False:
                problems.append(f"{path}: unknown field {key}")
            elif isinstance(extra, dict):
                problems.extend(validate(item, extra, root, f"{path}.{key}"))
    return problems


def load_schema(path: pathlib.Path = SCHEMA_FILE) -> Dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))


def snapshot_problems(text: str, schema: Optional[Dict[str, Any]] = None) -> List[str]:
    """Problems of a snapshot given as JSON text (unparseable text is one problem)."""
    try:
        value = json.loads(text)
    except ValueError as exc:
        return [f"$: not JSON ({exc})"]
    return validate(value, schema or load_schema())


def check_fixtures(schema_path: pathlib.Path = SCHEMA_FILE, fixtures: pathlib.Path = FIXTURES_DIR) -> List[str]:
    """Failures of the fixture set: a valid-* file with problems, an invalid-*/lenient-* file without, an unprefixed file."""
    schema = load_schema(schema_path)
    failures: List[str] = []
    files = sorted(fixtures.glob("*.json"))
    if not files:
        return [f"{fixtures}: no fixtures"]
    for f in files:
        problems = snapshot_problems(f.read_text(encoding="utf-8"), schema)
        if f.name.startswith("valid-"):
            if problems:
                failures.append(f"{f.name}: expected valid: {problems[0]}")
        elif f.name.startswith(("invalid-", "lenient-")):
            if not problems:
                failures.append(f"{f.name}: expected schema-invalid but it passes")
        else:
            failures.append(f"{f.name}: name must start with valid-, invalid- or lenient-")
    return failures


# ---- device transport --------------------------------------------------------------------------------------------

class Refused(RuntimeError):
    """The broker answered ok:false; ``code`` is its stable upper-case code."""

    def __init__(self, code: str, message: str, answer: Optional[dict] = None) -> None:
        super().__init__(message)
        self.code = code
        self.answer = answer


def _code_of(message: str) -> str:
    match = re.match(r"[A-Z][A-Z0-9_]+", message or "")
    return match.group(0) if match else "FUSION_REFUSED"


def broker_jar(serial: str, explicit: Optional[str], runner: Runner) -> str:
    """The jar the running broker was started with (its CLASSPATH), so the client matches the broker's classes."""
    if explicit:
        return explicit
    script = ("pid=$(pgrep -f org.agentos.lab.TaskBroker | head -n 1); "
              "[ -n \"$pid\" ] && tr '\\0' '\\n' < /proc/$pid/environ | sed -n 's/^CLASSPATH=//p' | head -n 1")
    proc = _adb.root_shell(serial, script, runner=runner, timeout=20, check=False)
    lines = (proc.stdout or "").strip().splitlines()
    candidate = lines[0].strip() if lines else ""
    return candidate.split(":")[0] if candidate.startswith("/") else DEFAULT_BROKER_JAR


class Device:
    """The phone as this tool sees it. Tests pass a fake ``runner`` (the adb stand-in) or replace the object."""

    def __init__(self, serial: str, runner: Runner = subprocess.run, jar: Optional[str] = None) -> None:
        self.serial = serial
        self.runner = runner
        self._jar = jar

    def jar(self) -> str:
        if self._jar is None:
            self._jar = broker_jar(self.serial, None, self.runner)
        return self._jar

    def call(self, request: dict, timeout: float = 60) -> dict:
        """One `haipro` op call; returns ``result`` or raises Refused / AdbError."""
        payload = base64.b64encode(json.dumps(request, separators=(",", ":")).encode("utf-8")).decode("ascii")
        script = f"CLASSPATH={shlex.quote(self.jar())} exec app_process /system/bin {shlex.quote(CLIENT_CLASS)} {payload}"
        proc = _adb.root_shell(self.serial, script, runner=self.runner, timeout=timeout, check=False)
        lines = [ln for ln in (proc.stdout or "").splitlines() if ln.strip().startswith("{")]
        if not lines:
            raise _adb.AdbError("FUSION_CLIENT_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-400:])
        try:
            answer = json.loads(lines[-1])
        except ValueError as exc:
            raise _adb.AdbError("FUSION_CLIENT_FAILED", f"unreadable answer: {lines[-1][:200]}") from exc
        if not isinstance(answer, dict) or not answer.get("ok"):
            message = str(answer.get("message", answer.get("code", ""))) if isinstance(answer, dict) else ""
            code = str(answer.get("code")) if isinstance(answer, dict) and answer.get("code") else _code_of(message)
            raise Refused(code, message or code, answer if isinstance(answer, dict) else None)
        result = answer.get("result", {})
        return result if isinstance(result, dict) else {"value": result}

    def read_file(self, path: str = FEED_FILE) -> str:
        proc = _adb.root_shell(self.serial, f"cat {shlex.quote(path)}", runner=self.runner, timeout=20, check=False)
        if proc.returncode != 0:
            raise _adb.AdbError("FUSION_FEED_MISSING", ((proc.stderr or "") + (proc.stdout or "")).strip()[-200:])
        return proc.stdout or ""


class Follower:
    """The reader rule every Fusion client follows: only a newer seq replaces the held snapshot; a new boot resets."""

    def __init__(self) -> None:
        self.seq = -1
        self.boot: Optional[str] = None

    def accept(self, snapshot: dict) -> Optional[str]:
        """``"new"``, ``"reboot"`` (boot changed: re-aligned) or None (stale or same seq: dropped)."""
        boot = snapshot.get("boot")
        seq = snapshot.get("seq")
        if not isinstance(seq, int) or isinstance(seq, bool):
            return None
        if self.boot is not None and boot != self.boot:
            self.boot, self.seq = boot, seq
            return "reboot"
        if seq <= self.seq:
            return None
        self.boot, self.seq = boot, seq
        return "new"


def watch(device: Device, *, after_seq: int = -1, wait_ms: int = MAX_WAIT_MS, count: int = 0,
          out: Callable[[str], None] = print) -> int:
    """Long-polls until ``count`` new snapshots were printed (0: forever). Returns how many were printed."""
    follower = Follower()
    follower.seq = after_seq
    printed = 0
    wait_ms = max(0, min(MAX_WAIT_MS, wait_ms))
    while count <= 0 or printed < count:
        request: Dict[str, Any] = {"action": "fusion/status", "waitMs": wait_ms}
        if follower.seq >= 0:
            request["afterSeq"] = follower.seq
            if follower.boot:
                # A restarted broker answers at once instead of waiting out the poll (its seq started again).
                request["boot"] = follower.boot
        snapshot = device.call(request, timeout=wait_ms / 1000 + 30)
        verdict = follower.accept(snapshot)
        if verdict is None:
            continue
        if verdict == "reboot":
            out(json.dumps({"event": "boot-changed", "boot": snapshot.get("boot"), "seq": snapshot.get("seq")}))
        out(json.dumps(snapshot, ensure_ascii=False, separators=(",", ":")))
        printed += 1
    return printed


def _task_spec(text: str) -> dict:
    path = pathlib.Path(text)
    raw = path.read_text(encoding="utf-8") if not text.lstrip().startswith("{") and path.is_file() else text
    try:
        spec = json.loads(raw)
    except ValueError as exc:
        raise _adb.AdbError("FUSION_ARG_INVALID", f"task spec is not JSON: {exc}") from exc
    if not isinstance(spec, dict) or "op" in spec or "action" in spec:
        raise _adb.AdbError("FUSION_ARG_INVALID", "task spec must be a JSON object without op/action")
    return spec


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro fusion feed", description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("dump", "watch", "inject"):
        p = sub.add_parser(name)
        p.add_argument("--serial")
        p.add_argument("--broker-jar")
        if name == "dump":
            p.add_argument("--status", action="store_true", help="ask the broker (fusion/status) instead of reading the file")
        if name == "watch":
            p.add_argument("--after-seq", type=int, default=-1)
            p.add_argument("--wait-ms", type=int, default=MAX_WAIT_MS)
            p.add_argument("--count", type=int, default=0, help="stop after N new snapshots (0: forever)")
        if name == "inject":
            p.add_argument("task", help="a task spec: a JSON file or inline JSON")
    check = sub.add_parser("check-fixtures")
    check.add_argument("--schema", default=str(SCHEMA_FILE))
    check.add_argument("--fixtures", default=str(FIXTURES_DIR))
    return parser


def main(argv: Sequence[str], runner: Runner = subprocess.run, env: Optional[dict] = None,
         device: Optional[Device] = None) -> int:
    ns = build_parser().parse_args(list(argv))
    if ns.command == "check-fixtures":
        failures = check_fixtures(pathlib.Path(ns.schema), pathlib.Path(ns.fixtures))
        for failure in failures:
            print(f"FAIL {failure}", file=sys.stderr)
        count = len(list(pathlib.Path(ns.fixtures).glob("*.json")))
        print(f"fusion feed fixtures: {count - len(failures)}/{count} as expected")
        return 1 if failures else 0
    try:
        if device is None:
            device = Device(_adb.resolve_serial(ns.serial, env=env, runner=runner), runner, ns.broker_jar)
        if ns.command == "dump":
            if ns.status:
                result: Any = device.call({"action": "fusion/status"})
            else:
                text = device.read_file()
                problems = snapshot_problems(text)
                if problems:
                    print(f"warning: {FEED_FILE} does not match {SCHEMA}: {problems[0]}", file=sys.stderr)
                try:
                    result = json.loads(text)
                except ValueError:
                    print(text)
                    return 1
        elif ns.command == "watch":
            watch(device, after_seq=ns.after_seq, wait_ms=ns.wait_ms, count=ns.count)
            return 0
        else:
            result = device.call(dict(_task_spec(ns.task), action="fusion/task/inject"))
    except Refused as exc:
        if exc.code == GROUP_UNAVAILABLE:
            print(f"refused: {GROUP_UNAVAILABLE} (that fusion group is not in this broker jar yet)", file=sys.stderr)
        else:
            if exc.answer is not None:
                print(json.dumps(exc.answer, ensure_ascii=False, indent=2))
            print(f"refused: {exc.code}: {exc}", file=sys.stderr)
        return 1
    except _adb.AdbError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 0
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
