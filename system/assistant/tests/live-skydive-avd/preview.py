"""Bounded preview of literal differences on an isolated QA desktop. No candidate JS is executed."""
from contextlib import contextmanager
from concurrent.futures import ThreadPoolExecutor
import json
import re
import secrets
import select
import shlex
import subprocess
import time
from pathlib import Path

import readability

HERE = Path(__file__).resolve().parent


def _read(proc, timeout=3):
    if not select.select([proc.stdout], [], [], timeout)[0]:
        raise TimeoutError("preview pipe timeout")
    msg = proc.stdout.readline()
    if not msg:
        raise RuntimeError("preview pipe closed")
    return msg


def _write(proc, msg):
    proc.stdin.write((json.dumps(msg, separators=(',', ':')) + '\n').encode())
    proc.stdin.flush()


def _stop(proc):
    try:
        proc.stdin.close()
        proc.wait(timeout=3)
    except (OSError, subprocess.TimeoutExpired):
        proc.kill()
        proc.wait()
    finally:
        proc.stdout.close()


def project(base):
    proc = subprocess.Popen(["node", HERE / "project.cjs"], stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, bufsize=-1)
    try:
        _write(proc, {"base": base})
        start = json.loads(_read(proc, 10))
        if not isinstance(start.get("source"), str):
            raise ValueError("preview instrumentation failed")
        return proc, start
    except BaseException:
        _stop(proc)
        raise


def instrument(source, scope):
    if not re.fullmatch('sky-voice-[a-f0-9]{20}', scope):
        raise ValueError("Bad preview scope")
    template = (HERE / "preview.tsx.inc").read_text().replace("PREVIEW_SCOPE", scope)
    code = source.decode()
    for before, after in [
        ("  const store = useMemo", "  const __preview = useLivePreview();\n  const store = useMemo"),
        ("<Program apps=", "<Program {...{__preview}} apps="),
    ]:
        if code.count(before) != 1:
            raise ValueError("QA desktop changed")
        code = code.replace(before, after)
    return (template + "\n" + code).encode()


@contextmanager
def pipe(ui, scope):
    """Only private cache data on 5588. Data is read from stdin and never evaluated by sh."""
    ui._target()
    if not re.fullmatch('sky-voice-[a-f0-9]{20}', scope) or ui.ADB[-1] != "emulator-5588":
        raise ValueError("Wrong target")
    # Same app-private owner and label as the isolated desktop cache directory.
    script = """
set -eu
umask 077
test "$(getprop ro.kernel.qemu)" = 1
test "$(settings get secure taku_onboarding_test_mode)" = 1
test "$(am get-current-user)" = 0
cd /data/user/0/org.agentos.agent/cache
f=PREVIEW_SCOPE.json
u=$(stat -c %u .)
c=$(stat -c %C .)
test "$u" -ge 10000
test ! -e "$f"; test ! -L "$f"
test ! -e "$f.tmp"; test ! -L "$f.tmp"
trap 'rm -f "$f" "$f.tmp"' EXIT
echo open
while IFS= read -r line; do
  printf '%s' "$line" > "$f.tmp"
  chown "$u:$u" "$f.tmp"
  chcon "$c" "$f.tmp"
  mv -f "$f.tmp" "$f"
  echo applied
done
""".replace("PREVIEW_SCOPE", scope)
    proc = subprocess.Popen(ui.ADB + ["shell", "-T", "su 0 sh -c " + shlex.quote(script)],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        if _read(proc, 7).strip() != b"open":
            raise RuntimeError("Preview cache not ready")
        yield proc
    finally:
        _stop(proc)
        if proc.returncode:
            raise RuntimeError("Preview transport failed")


def display(patch, request, background):
    """Use the same contrast recommendation as review; do not replace explicit hex requests."""
    if not patch or not isinstance(patch, dict) or len(patch) > 64:
        return None
    filtered = {}
    for k, item in patch.items():
        if not re.fullmatch(r'\d{1,4}', k) or not isinstance(item, dict):
            return None
        data = {}
        for prop, value in item.items():
            if prop == 'text' and isinstance(value, str) and len(value) <= 180 and all(ord(c) >= 32 for c in value):
                data[prop] = value
            elif prop == 'color' and isinstance(value, str) and re.fullmatch(r'#[a-fA-F0-9]{6}', value):
                if background and not re.search(r'#[a-fA-F0-9]{3,8}\b', request):
                    value = readability.tint(value, background) or value
                data[prop] = value
            elif prop == 'size' and type(value) in (float, int) and 10 <= value <= 128:
                data[prop] = value
            else:
                return None
        if data:
            filtered[k] = data
    if not filtered or len(json.dumps(filtered)) > 8000:
        return None
    return filtered


class Preview:
    """Serialize work off the SSE reader. Caller always retains the final validated TSX."""
    def __init__(self, base):
        self.base = base
        scope = "sky-voice-" + secrets.token_hex(10)
        self.parser, start = project(base)
        self.source = start["source"]
        self.count = start["count"]
        self.scope = scope

    def close(self):
        _stop(self.parser)

    @contextmanager
    def sending(self, ui, model, record, current, request, background):
        metrics = record["stream"] = []
        last = None
        broken = False

        def post(proc, values):
            _write(proc, values)
            if _read(proc).strip() != b"applied":
                raise RuntimeError("Preview not acknowledged")

        def one(source, row):
            nonlocal last, broken
            if broken or not current():
                row["state"] = "skipped"
                return
            try:
                _write(self.parser, dict(candidate=source))
                projected = json.loads(_read(self.parser))
                patch = display(projected.get("patch"), request(), background)
                row["parsed_ns"] = time.monotonic_ns()
                if projected.get("reset") and last and current():
                    post(proc, {})
                    last = None
                    row.update(state="reset", sent_ns=time.monotonic_ns())
                    return
                if not patch:
                    row["state"] = "defer"
                    return
                if patch == last:
                    row["state"] = "unchanged"
                    return
                if not current():
                    row["state"] = "stale"
                    return
                post(proc, patch)
                row.update(state="cache_ack", nodes=len(patch), sent_ns=time.monotonic_ns())
                last = patch
            except (OSError, TimeoutError, RuntimeError, ValueError, TypeError) as exc:
                broken = True
                row["state"] = type(exc).__name__

        with pipe(ui, self.scope) as proc:
            with ThreadPoolExecutor(max_workers=1) as worker:
                jobs = []
                def queue(source):
                    if len(jobs) >= 36:
                        return
                    row = {"source_ns": time.monotonic_ns()}
                    metrics.append(row)
                    jobs.append(worker.submit(one, source, row))
                old = model.on_source
                model.on_source = queue
                try:
                    yield
                finally:
                    model.on_source = old
                    for job in jobs:
                        job.result()

