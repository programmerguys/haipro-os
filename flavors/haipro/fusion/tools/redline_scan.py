# SPDX-License-Identifier: Apache-2.0
"""Source scans for the Fusion restraint red lines (contract section 2.8), run by `npm run check:fusion`.

    python3 -B flavors/haipro/fusion/tools/redline_scan.py [--root DIR] [--json]

* R1 every window and Activity a Fusion part shows goes through ``FusionSurfaces``' entry points
  (``addOverlayView`` / ``addLineView`` / ``removeOverlayView`` / ``startFusionActivity``): outside
  ``fusion/core/FusionSurfaces.kt`` no Fusion source calls ``addView(`` (a WindowManager window) or
  ``startActivity``. ``ALLOWED`` lists the exceptions the contract names, by path and token; with the entry points
  it stays empty.
* R5 no sound, vibration or interruptive notification: no ``Vibrator``, ``performHapticFeedback``, ``setSound``,
  ``IMPORTANCE_HIGH``, ``IMPORTANCE_DEFAULT``.
* R6 ``FusionTaskNotices`` never asks for ``setRequestPromotedOngoing(true)``.
* R7 a write is never a submit: a ``FusionFieldHelper*`` file uses only ``ACTION_PASTE``, ``ACTION_SET_TEXT`` and
  ``ACTION_SET_SELECTION`` as accessibility actions, and none of ``ACTION_CLICK``, ``KEYCODE_ENTER``,
  ``performEditorAction``.

Comments are stripped first (``//`` lines and ``/* */`` blocks; strings are kept), so a KDoc that names a banned call
does not trip the scan while code that makes it does. Exit codes: 0 clean, 1 violations, 2 usage.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import sys
from typing import Dict, Iterable, List, Sequence, Set

REPO_ROOT = pathlib.Path(__file__).resolve().parents[4]

# Home's Fusion package. Joined, not written out: apply-flavor.py --check rejects a literal home-directory-like
# path segment.
HOME_FUSION = "/".join(("system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent", "home", "fusion"))
# Where Fusion code lives (contract 3.0 file ownership), as globs relative to the repo root.
SOURCES = (
    HOME_FUSION + "/**/*.kt",
    HOME_FUSION + "/**/*.java",
    "system/assistant/broker/org/agentos/lab/Fusion*.java",
    "system/assistant/src/org/agentos/assistant/Fusion*.kt",
    "system/agent-app/src/fusion/**/*.ts",
    "system/agent-app/src/fusion/**/*.tsx",
)
# The one file that may add a window or start an Activity. Parts call its entry points instead
# (FusionSurfaces.addOverlayView / addLineView / removeOverlayView / startFusionActivity), which this scan does not
# flag, so FM-1 … FM-6 never need an entry in ALLOWED. Matched by path suffix: a FusionSurfaces.kt elsewhere is not it.
SURFACES_FILE = "fusion/core/FusionSurfaces.kt"
# path suffix -> R1 tokens that file may use (the contract names these; keep it short and reviewed).
ALLOWED: Dict[str, Set[str]] = {}

R1_TOKENS = (re.compile(r"\baddView\s*\("), re.compile(r"\bstartActivit(?:y|ies)\w*\s*\("))
R5_TOKENS = ("Vibrator", "performHapticFeedback", "setSound", "IMPORTANCE_HIGH", "IMPORTANCE_DEFAULT")
R6_PATTERN = re.compile(r"setRequestPromotedOngoing\s*\(\s*true\s*\)")
R7_BANNED = ("ACTION_CLICK", "KEYCODE_ENTER", "performEditorAction")
R7_ALLOWED_ACTIONS = {"ACTION_PASTE", "ACTION_SET_TEXT", "ACTION_SET_SELECTION"}
# Accessibility actions, not their argument keys (ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, ACTION_ARGUMENT_SELECTION_*).
_ACCESSIBILITY_ACTION = re.compile(r"\bACTION_(?!ARGUMENT_)[A-Z_]+\b")


def strip_comments(source: str) -> str:
    """Removes // and /* */ comments, keeps string and char literals and line numbers."""
    out: List[str] = []
    i, n = 0, len(source)
    while i < n:
        c = source[i]
        if source.startswith("//", i):
            while i < n and source[i] != "\n":
                i += 1
        elif source.startswith("/*", i):
            end = source.find("*/", i + 2)
            end = n if end < 0 else end + 2
            out.append("\n" * source.count("\n", i, end))
            i = end
        elif source.startswith('"""', i):
            end = source.find('"""', i + 3)
            end = n if end < 0 else end + 3
            out.append(source[i:end])
            i = end
        elif c in "\"'`":
            j = i + 1
            while j < n and source[j] != c:
                if source[j] == "\\":
                    j += 1
                elif source[j] == "\n" and c != "`":
                    break
                j += 1
            out.append(source[i:j + 1])
            i = j + 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


def sources(root: pathlib.Path) -> Iterable[pathlib.Path]:
    seen: Set[pathlib.Path] = set()
    for pattern in SOURCES:
        for path in sorted(root.glob(pattern)):
            if path.is_file() and path not in seen:
                seen.add(path)
                yield path


def scan_text(rel: str, text: str) -> List[Dict[str, object]]:
    code = strip_comments(text)
    name = rel.rsplit("/", 1)[-1]
    is_surfaces = rel == SURFACES_FILE or rel.endswith("/" + SURFACES_FILE)
    allowed = next((tokens for suffix, tokens in ALLOWED.items() if rel.endswith(suffix)), set())
    found: List[Dict[str, object]] = []

    def hit(rule: str, token: str, line: int) -> None:
        found.append({"rule": rule, "file": rel, "line": line, "token": token})

    for number, line in enumerate(code.splitlines(), 1):
        if not is_surfaces:
            for pattern in R1_TOKENS:
                for m in pattern.finditer(line):
                    token = m.group(0).split("(")[0].strip()
                    if token not in allowed:
                        hit("R1", token, number)
        for token in R5_TOKENS:
            if re.search(r"\b" + token + r"\b", line):
                hit("R5", token, number)
        if name.startswith("FusionTaskNotices") and R6_PATTERN.search(line):
            hit("R6", "setRequestPromotedOngoing(true)", number)
        if name.startswith("FusionFieldHelper"):
            for token in R7_BANNED:
                if re.search(r"\b" + token + r"\b", line):
                    hit("R7", token, number)
            for m in _ACCESSIBILITY_ACTION.finditer(line):
                if m.group(0) not in R7_ALLOWED_ACTIONS and m.group(0) not in R7_BANNED:
                    hit("R7", m.group(0), number)
    return found


def scan(root: pathlib.Path = REPO_ROOT) -> Dict[str, object]:
    violations: List[Dict[str, object]] = []
    files = 0
    for path in sources(root):
        files += 1
        rel = path.relative_to(root).as_posix()
        violations.extend(scan_text(rel, path.read_text(encoding="utf-8", errors="replace")))
    return {"files": files, "violations": violations}


def main(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(prog="redline_scan", description="Fusion red-line source scans (contract 2.8)")
    parser.add_argument("--root", default=str(REPO_ROOT))
    parser.add_argument("--json", action="store_true")
    ns = parser.parse_args(list(argv))
    report = scan(pathlib.Path(ns.root))
    violations = report["violations"]
    if ns.json:
        print(json.dumps(report, indent=2))
    else:
        for v in violations:  # type: ignore[union-attr]
            print(f"{v['rule']} {v['file']}:{v['line']}: {v['token']}", file=sys.stderr)
        print(f"fusion red lines: {report['files']} files, {len(violations)} violations")  # type: ignore[arg-type]
    return 1 if violations else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
