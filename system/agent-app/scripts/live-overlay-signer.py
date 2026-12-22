#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Single-session QA overlay signer. The caller holds the existing hotpush writer lock."""

import contextlib
import json
import os
from pathlib import Path
import runpy
import sys


def load_publisher(path):
    """Preflight the original CLI and its OpenSSL capability probe once per worker."""
    if not path.is_absolute() or path.name != "hot-bundle-publish.py":
        raise ValueError
    module = runpy.run_path(str(path))
    ota = module["otalib"]
    selected = Path(ota._openssl()).absolute()

    # Reuse only the probe result. Fail closed if the executable changes.
    # Keep owner_only, base layer validation, signature and key id generation
    # inside the original publisher on every call, including repeated inputs.
    def identity():
        st = selected.stat()
        return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns

    expected = identity()

    def probed_binary():
        if identity() != expected:
            raise RuntimeError
        return str(selected)

    ota.openssl_binary = probed_binary
    return module["main"]


def sign(publish, work, key, request):
    if set(request) != {"id", "overlay", "buildId", "rollbackIndex"}:
        raise ValueError
    overlay = Path(request["overlay"])
    if not overlay.is_absolute() or overlay.name != "overlay.hbc" or overlay.is_symlink():
        raise ValueError
    overlay = overlay.resolve(strict=True)
    if not overlay.is_relative_to(work) or not overlay.is_file():
        raise ValueError
    if not isinstance(request["buildId"], str) or type(request["rollbackIndex"]) is not int:
        raise ValueError

    # The Node publisher removes the old signed directory before each call.
    # Never write into a pre-existing tree, including a redirected delta path.
    out = work / "overlay-signed"
    out.mkdir(mode=0o700)
    return publish([
        "sign-overlay", "--signing-key", str(key), "--overlay", str(overlay),
        "--base-dir", str(work / "base-signed"), "--out-dir", str(out),
        "--build-id", request["buildId"], "--rollback-index", str(request["rollbackIndex"]),
    ]) == 0


def main():
    sys.dont_write_bytecode = True
    os.umask(0o077)
    # Never relay CLI output, paths, or parsing errors into the private JSONL channel.
    output = sys.stdout

    def emit(**fields):
        print(json.dumps(fields, separators=(",", ":")), file=output, flush=True)

    with open(os.devnull, "w") as sink, contextlib.redirect_stderr(sink), contextlib.redirect_stdout(sink):
        try:
            publisher, work, key = map(Path, sys.argv[1:])
            if not work.is_absolute() or not work.is_dir():
                raise ValueError
            work = work.resolve(strict=True)
            publish = load_publisher(publisher)
        except (Exception, SystemExit):
            emit(ready=False)
            return 1
        emit(ready=True)
        while True:
            ident = None
            try:
                line = sys.stdin.buffer.readline(16385)
                if not line:
                    return 0
                if len(line) > 16384 or not line.endswith(b"\n"):
                    raise ValueError
                request = json.loads(line)
                if type(request["id"]) is not int or request["id"] <= 0:
                    raise ValueError
                ident = request["id"]
                if not sign(publish, work, key, request):
                    raise ValueError
            except (Exception, SystemExit):
                emit(id=ident, ok=False)
                return 1
            emit(id=ident, ok=True)


if __name__ == "__main__":
    sys.exit(main())
