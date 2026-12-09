# SPDX-License-Identifier: Apache-2.0
"""The three adb helpers every `haipro live` tool shares: which device, a root shell on it, and an atomic push.

Atomic push follows the on-device recipe the hot inbox already relies on: stage the file, copy it next to its
target as ``<name>.part``, give it the owner and SELinux label of a reference directory (``stat -c %u:%g`` /
``stat -c %C``), then ``mv`` it into place. A reader (FileObserver, WatchService, a policy host) only ever sees a
complete file, and the rename is the trigger.

Every function takes ``runner`` (default ``subprocess.run``) so tests can stand in a fake adb.
"""

from __future__ import annotations

import os
import posixpath
import re
import shlex
import subprocess
import uuid
from typing import Callable, Mapping, Optional, Sequence

Runner = Callable[..., subprocess.CompletedProcess]
SERIAL_ENV = ("HAIPRO_SERIAL", "ANDROID_SERIAL")
STAGING_DIR = "/data/local/tmp"
_REMOTE = re.compile(r"/[A-Za-z0-9._/@+-]+")
# The root-shell prefix: `su 0` only when the adb shell is not already uid 0. A userdebug Pixel 9 with direct-root
# adb (`adb shell` is uid=0) has no `su` binary at all, while other devices need `su 0`; the device decides per call.
ROOT_SH_C = '$([ "$(id -u)" = 0 ] || echo su 0) sh -c '


def root_sh_c(script: str) -> str:
    """The `adb shell` argument that runs ``script`` as root, with or without a `su` binary on the device."""
    return ROOT_SH_C + shlex.quote(script)


class AdbError(RuntimeError):
    """A structured failure: ``code`` is an upper-case token (ADB_NO_DEVICE, ADB_PUSH_FAILED, …)."""

    def __init__(self, code: str, detail: str = "") -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.detail = detail


def adb_base(serial: Optional[str]) -> list:
    return ["adb", *(["-s", serial] if serial else [])]


def resolve_serial(explicit: Optional[str] = None, *, env: Optional[Mapping[str, str]] = None,
                   runner: Runner = subprocess.run) -> str:
    """``--serial``, else $HAIPRO_SERIAL / $ANDROID_SERIAL, else the only device `adb devices` lists."""
    if explicit:
        return explicit
    environment = os.environ if env is None else env
    for name in SERIAL_ENV:
        if environment.get(name):
            return environment[name]
    proc = runner(["adb", "devices"], capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise AdbError("ADB_UNAVAILABLE", (proc.stderr or "").strip()[:200])
    ready = []
    for line in (proc.stdout or "").splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            ready.append(parts[0])
    if not ready:
        raise AdbError("ADB_NO_DEVICE", "no device in `adb devices`; pass --serial")
    if len(ready) > 1:
        raise AdbError("ADB_MANY_DEVICES", "several devices (" + ", ".join(ready) + "); pass --serial")
    return ready[0]


def root_shell(serial: Optional[str], script: str, *, runner: Runner = subprocess.run, timeout: float = 60,
               check: bool = True) -> subprocess.CompletedProcess:
    """Runs a POSIX sh script as root on the device (``root_sh_c``: direct when uid 0, else ``su 0``)."""
    cmd = [*adb_base(serial), "shell", root_sh_c(script)]
    try:
        proc = runner(cmd, capture_output=True, text=True, timeout=timeout, check=False)
    except subprocess.TimeoutExpired as exc:
        raise AdbError("ADB_ROOT_SHELL_TIMEOUT", f"{timeout}s") from exc
    if check and proc.returncode != 0:
        raise AdbError("ADB_ROOT_SHELL_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    return proc


def _remote_path(path: str, what: str) -> str:
    if not _REMOTE.fullmatch(path) or "/../" in path + "/" or path.endswith("/"):
        raise AdbError("ADB_BAD_PATH", f"{what}: {path!r}")
    return path


def atomic_push(serial: Optional[str], local: str, remote: str, *, like: Optional[str] = None,
                mode: Optional[str] = None, runner: Runner = subprocess.run, timeout: float = 120) -> None:
    """Pushes ``local`` to ``remote`` so it appears complete in one rename.

    The new file gets the owner and SELinux label of ``like`` (default: the target's directory). When the target
    directory does not exist it is created with ``like``'s owner and label, so ``like`` is required then.
    ``mode`` is an octal string such as ``"0640"``.
    """
    remote = _remote_path(remote, "remote")
    directory = posixpath.dirname(remote)
    reference = _remote_path(like, "like") if like else directory
    if mode is not None and not re.fullmatch(r"0?[0-7]{3}", mode):
        raise AdbError("ADB_BAD_MODE", mode)
    if not os.path.isfile(local):
        raise AdbError("ADB_LOCAL_MISSING", local)
    staged = f"{STAGING_DIR}/haipro-live-{uuid.uuid4().hex}.part"
    proc = runner([*adb_base(serial), "push", local, staged], capture_output=True, text=True, timeout=timeout, check=False)
    if proc.returncode != 0:
        raise AdbError("ADB_PUSH_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    q = shlex.quote
    tmp = remote + ".part"
    script = "\n".join([
        "set -e",
        f"trap 'rm -f {q(staged)} {q(tmp)}' EXIT",
        f"ref={q(reference)}",
        f"if [ ! -d {q(directory)} ]; then",
        f"  if [ \"$ref\" = {q(directory)} ]; then echo ADB_TARGET_DIR_MISSING >&2; exit 3; fi",
        f"  mkdir -p {q(directory)}",
        f"  chown \"$(stat -c %u:%g \"$ref\")\" {q(directory)}",
        f"  chcon \"$(stat -c %C \"$ref\")\" {q(directory)}",
        "fi",
        "owner=$(stat -c %u:%g \"$ref\"); label=$(stat -c %C \"$ref\")",
        f"cp {q(staged)} {q(tmp)}",
        f"chown \"$owner\" {q(tmp)}",
        f"chcon \"$label\" {q(tmp)}",
        *([f"chmod {q(mode)} {q(tmp)}"] if mode else []),
        f"mv -f {q(tmp)} {q(remote)}",
    ])
    root_shell(serial, script, runner=runner, timeout=timeout)


__all__: Sequence[str] = ("AdbError", "adb_base", "resolve_serial", "root_shell", "atomic_push")
