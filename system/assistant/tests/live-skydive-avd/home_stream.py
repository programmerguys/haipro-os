"""Take an optional, useful JSX boundary without delaying the final Home."""
from pathlib import Path
import re
import subprocess
from threading import Event
from time import monotonic_ns

import milestones

BOUNDARY = re.compile(r"\{\s*/\*\s*@live\s*\*/\s*\}")
PARSER = Path(__file__).with_name("jsx_prefix.cjs")


def close_prefix(source):
    try:
        result = subprocess.run(["node", PARSER], input=source, encoding="utf-8",
                                capture_output=True, timeout=2, check=True)
        return milestones.source(result.stdout) if result.stdout else None
    except (subprocess.SubprocessError, OSError, milestones.InvalidStream):
        return None


class Prefix:
    """A slow stream gets an early checked build. A fast stream coalesces to one."""
    def __init__(self):
        self.raw = ""
        self.event = Event()
        self.stats = {"result": "no_boundary"}

    def push(self, delta):
        if self.event.is_set() or len(self.raw) > milestones.MAX_BYTES:
            return
        self.raw += delta
        match = BOUNDARY.search(self.raw)
        if match:
            self.raw = self.raw[:match.start()].strip()
            if self.raw.startswith(("\x60\x60\x60tsx\n", "\x60\x60\x60typescript\n", "\x60\x60\x60\n")):
                self.raw = self.raw.split("\n", 1)[1]
            self.stats.update(boundary_ns=monotonic_ns(), prefix_chars=len(self.raw))
            self.event.set()

    def await_candidate(self, future):
        while not future.done() and not self.event.wait(.008):
            pass
        if not self.event.is_set():
            return None
        if future.done():
            self.stats["result"] = "coalesced"
            return None
        code = close_prefix(self.raw)
        self.stats["compiled_ns"] = monotonic_ns()
        if code is None:
            self.stats["result"] = "prefix_incomplete"
            return None
        if future.done():
            self.stats["result"] = "coalesced"
            return None
        return code
