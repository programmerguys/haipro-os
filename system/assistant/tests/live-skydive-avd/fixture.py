"""Reversible setup for bench.py in the isolated warm/skydive-loop directory.

    with mounted(Path("run-001")) as folder:
        measure.benchmark(folder, send_voice)

Pass that same fresh output directory to the benchmark. No setup or teardown is
included in the speech timing. Setup and recovery each use the normal signed cut.
"""
from contextlib import contextmanager
from hashlib import sha256
import json
from pathlib import Path
import secrets
import tempfile
import time

APP_SOURCE = Path(__file__).resolve().parents[3] / "agent-app"
SCOPE = b'cerebras-preview-a07f430c1712'
WORKER = Path("scripts/live-check-worker.cjs")
SESSION = Path("scripts/live-desktop-session.mjs")
SIGNER = Path("scripts/live-overlay-signer.py")
SESSION_BASE_SHA = "8d3345f184b8d94a664f887d0e11f69582ba030c5b77a8736f0d56e917dd99ab"
MODULES = (Path("src/livehome/PersonalDesktop.tsx"), Path("src/livehome/desktopContract.ts"))


def _read(path):
    if path.is_symlink():
        raise RuntimeError("QA_FIXTURE_SYMLINK")
    return path.read_bytes() if path.exists() else None


def _write(ui, path, content):
    if path == ui.HERE / "harness.tsx":
        # liveui.source() compares the active wrapper against this companion.
        with tempfile.NamedTemporaryFile(dir=ui.HERE, delete=False) as tmp:
            tmp.write(content)
        try:
            Path(tmp.name).replace(path)
        finally:
            Path(tmp.name).unlink(missing_ok=True)
    elif content is None:
        path.unlink(missing_ok=True)
    else:
        ui._replace(path, content)


def _cut(ui, folder):
    folder.mkdir(mode=0o700)
    ui._target()
    before = ui._capture(folder / "before.png")
    report = ui._cut(before, ui.STAMP(), folder)
    receipt = report["commit"]
    ui._target()
    slot = json.loads(ui._cmd(ui.ADB + [
        "shell", "su 0 cat /data/data/org.agentos.agent/files/hot_slots/active_slot.json"
    ]))
    if not (receipt["status"] == slot["status"] == "COMMITTED" and receipt["outcome"] == "cut"
            and receipt["buildId"] and receipt["buildId"] == slot["launch"]["buildId"]
            and receipt["pidBefore"] and receipt["pidBefore"] == receipt["pidAfter"]):
        raise RuntimeError("QA_FIXTURE_COMMIT_UNVERIFIED")
    time.sleep(.65)
    ui._target()
    ui._capture(folder / "screen.png")


def _prepare(ui, root, renderer=None, *, empty=False, journey=False):
    if journey and not empty:
        raise ValueError('JOURNEY_REQUIRES_ISOLATED_HOME')
    """Check every precondition before replacing the first file."""
    if empty:
        if renderer is not None:
            raise ValueError("An empty desktop cannot use a prior preview")
        from empty_fixture import source as blank_source
        source = blank_source().encode("utf-8")
        if journey:
            source = _read(Path(__file__).with_name("journey-home.tsx.inc"))
            if not source or sha256(source).hexdigest() != "44623144b35f1a61b06bf0e4946cab25a7b6accdc940c4844258242e1bc4688b":
                raise RuntimeError("QA_LAUNCHER_CHANGED")
    else:
        source = _read(root / "base/ready.tsx")
        status = json.loads((root / "base/status.json").read_text())
        if not source or sha256(source).hexdigest() != status["sha"]:
            raise RuntimeError("QA_FIXTURE_BASE_CHANGED")
    wrapper = ui.HERE / "harness.tsx"
    previous = _read(root / "original-harness.tsx")
    if not previous or previous.count(SCOPE) != 1 or _read(wrapper) != previous:
        raise RuntimeError("QA_FIXTURE_WRAPPER_CHANGED")
    # A new state namespace prevents a previous trial's paused timer reappearing.
    token = renderer.scope if renderer else "sky-voice-" + secrets.token_hex(10)
    scoped = previous.replace(SCOPE, token.encode())
    files = {ui.APP / rel: (APP_SOURCE / rel).read_bytes() for rel in MODULES}
    files.update({ui.CHECK: (APP_SOURCE / "scripts/onboard-check.mjs").read_bytes(),
                  ui.PAGE: source, ui.HARNESS: scoped})
    expected = json.loads((ui.BACK / "manifest.json").read_text())
    if set(expected) != {str(p.relative_to(ui.APP)) for p in files}:
        raise RuntimeError("QA_FIXTURE_UNEXPECTED_MANIFEST")
    if renderer:
        import preview
        if renderer.base.encode() != source:
            raise RuntimeError("QA_PREVIEW_BASE_MISMATCH")
        page = ui.APP / "src/livehome/PersonalDesktop.tsx"
        files[page] = preview.instrument(files[page], renderer.scope)
        files[ui.PAGE] = renderer.source.encode()
    if journey:
        builder = Path('scripts/live-desktop-builder.cjs')
        previous_builder = _read(ui.APP / builder)
        candidate = _read(APP_SOURCE / builder)
        if not candidate or not previous_builder or (previous_builder != candidate and
                sha256(previous_builder).hexdigest() != '22c90943e7a1b7dcf97c9039b29f357d02a916ebd337e118daf300da4b98af9a'):
            raise RuntimeError('QA_DESKTOP_BUILDER_CHANGED')
        files[ui.APP / builder] = candidate
        # Stage the same layout-free library that the onboard desktop uses.
        known = {
            "inputs.tsx": "b07dc1f02ddf0cb7c7213db9c6df0ccfe590784fecf58c2ea69611610cae61ce",
            "index.ts": "24e7d907d705bf208ac871c06a5e2fc79e76ad08a36ab782cbb7c617c800074a",
            "core.tsx": "644fc925aac9ff26eb9a9775d12862f4c4905d2e2520cdb64add210f375651c5",
        }
        for name in (*known, "composition.tsx", "material.tsx", "marks.tsx", "selection.tsx", "visual.tsx"):
            rel = Path("src/livekit") / name
            data = _read(APP_SOURCE / rel)
            if not data:
                raise RuntimeError("MISSING_COMPOSITION_LIBRARY")
            installed = _read(ui.APP / rel)
            if installed != data and installed is not None and sha256(installed).hexdigest() != known.get(name):
                raise RuntimeError("UNEXPECTED_COMPOSITION_LIBRARY")
            files[ui.APP / rel] = data
    if renderer or empty:
        publisher = ui.APP / "scripts/live-hotpush.mjs"
        value = _read(publisher)
        if sha256(value).hexdigest() not in {
            "e0da75287fef806d56bcd82ff88bcef42edf43fd5ae2b502381aee30c8ad30fa",
            sha256(_read(APP_SOURCE / "scripts/live-hotpush.mjs")).hexdigest()
        }:
            raise RuntimeError("QA_PUBLISHER_CHANGED")
        files[publisher] = _read(APP_SOURCE / "scripts/live-hotpush.mjs")
    if empty:
        for rel in (SESSION, SIGNER):
            source = _read(APP_SOURCE / rel)
            if not source:
                raise RuntimeError("QA_FIXTURE_SCRIPT_MISSING: " + rel.name)
            files[ui.APP / rel] = source
    files[ui.APP / WORKER] = (APP_SOURCE / WORKER).read_bytes()
    files[wrapper] = scoped
    original = {p: _read(p) for p in files}
    if empty:
        session, signer = ui.APP / SESSION, ui.APP / SIGNER
        if original[session] != files[session] and (
                not original[session] or sha256(original[session]).hexdigest() != SESSION_BASE_SHA):
            raise RuntimeError("QA_FIXTURE_SESSION_CHANGED")
        if original[signer] is not None and original[signer] != files[signer]:
            raise RuntimeError("QA_FIXTURE_SIGNER_CHANGED")
    for rel, digest in expected.items():
        path = ui.APP / rel
        data = original[path]
        if ui.APP not in path.resolve().parents or (sha256(data).hexdigest() if data is not None else None) != digest:
            raise RuntimeError("QA_FIXTURE_SNAPSHOT_CHANGED")
    if not original[ui.APP / WORKER] or original[ui.APP / WORKER] != _read(root / "original-worker.cjs"):
        raise RuntimeError("QA_FIXTURE_WORKER_CHANGED")
    return files, original


def _restore(ui, folder, staged, original):
    # replay writes ready.tsx before it swaps the source. Never roll back
    # a snapshot from an unrelated editor, even if the benchmark raised.
    for path, data in staged.items():
        current = _read(path)
        if current == data or current == original[path]:
            continue
        if path == ui.PAGE and current and any(
            not file.parent.is_symlink() and _read(file) == current
            for file in folder.glob("[0-9][0-9]/ready.tsx")
        ):
            continue
        raise RuntimeError("QA_FIXTURE_OWNERSHIP_LOST: " + path.name)
    for path in reversed(staged):
        _write(ui, path, original[path])
    if any(_read(p) != content for p, content in original.items()):
        raise RuntimeError("QA_FIXTURE_RESTORE_MISMATCH")


def _restore_cut(ui, folder):
    """Retry restoring the original only after a confirmed rollback to our own QA slot."""
    evidence = folder / "fixture"
    restore = evidence / "restore"
    try:
        _cut(ui, restore)
    except RuntimeError:
        if not (restore / "commit.json").is_file():
            raise
        receipt = json.loads(_read(restore / "commit.json"))
        if receipt.get("status") != "ROLLED_BACK" or receipt.get("outcome") != "rollback":
            raise
        ours = [evidence / "mount/commit.json", *folder.glob("[0-9][0-9]/receipt.json")]
        owned = {r["buildId"] for path in ours if path.is_file()
                 for r in [json.loads(_read(path))]
                 if r.get("status") == "COMMITTED" and r.get("outcome") == "cut"}
        ui._target()
        slot = json.loads(ui._cmd(ui.ADB + [
            "shell", "su 0 cat /data/data/org.agentos.agent/files/hot_slots/active_slot.json"
        ]))
        if (slot.get("status") != "COMMITTED" or slot.get("pending") is not None
                or slot.get("launch", {}).get("buildId") not in owned):
            raise
        _cut(ui, evidence / "recovery")


@contextmanager
def mounted(folder: Path, renderer=None, *, empty=False, journey=False):
    import liveui as ui

    root = Path.cwd()
    folder = Path(folder).resolve()
    if (root != ui.HERE / "warm/skydive-loop" or ui.ADB[-2:] != ["-s", "emulator-5588"]
            or root not in folder.parents):
        raise RuntimeError("QA_FIXTURE_WRONG_TARGET")
    folder.mkdir(mode=0o700, exist_ok=True, parents=True)
    if any(folder.iterdir()):
        raise FileExistsError("Choose an empty benchmark directory")
    evidence = folder / "fixture"
    evidence.mkdir(mode=0o700)
    staged = {}
    dispatched = False
    restored = False
    try:
        with ui._lock():
            ui._target()
            files, original = _prepare(ui, root, renderer, empty=empty, journey=journey)
            for path, content in files.items():
                if empty and path in (ui.APP / SESSION, ui.APP / SIGNER):
                    if _read(path) != original[path]:
                        raise RuntimeError("QA_FIXTURE_OWNERSHIP_LOST: " + path.name)
                    if content == original[path]:
                        continue
                staged[path] = content
                _write(ui, path, content)
            ui._check(ui.source())
            dispatched = True
            _cut(ui, evidence / "mount")
        # replay.server owns liveui's non-reentrant lock during measurement.
        yield folder
    finally:
        try:
            if staged:
                with ui._lock():
                    _restore(ui, folder, staged, original)
                    if dispatched:
                        _restore_cut(ui, folder)
                    restored = True
        finally:
            summary = folder / "summary.json"
            if summary.is_file() and not summary.is_symlink():
                details = json.loads(_read(summary))
                details["restored"] = restored
                if not restored:
                    details["ok"] = False
                    details["phase"] = "restore"
                with tempfile.NamedTemporaryFile(dir=folder, delete=False) as tmp:
                    tmp.write((json.dumps(details, ensure_ascii=False, indent=2) + "\n").encode())
                Path(tmp.name).replace(summary)
