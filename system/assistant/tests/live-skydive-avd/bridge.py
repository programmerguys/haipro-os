"""ADB-only connection for the LiveOS QA AVD. Auth data never goes to disk."""
from contextlib import contextmanager, suppress
import json
import secrets
import re
import socket
import struct
import sys
import subprocess
import time

PACKAGE = "org.haipro.liveos.skyqa"
ADB = ["adb", "-s", "emulator-5588"]


def adb(*args):
    return subprocess.check_output([*ADB, *args], timeout=15, text=True).strip()


class Bridge:
    def __init__(self, port):
        self.port = int(port)
        self._active = None

    def events(self, op, *, png=b"", **fields):
        header = json.dumps(dict(op=op, png=len(png), pcm=0, **fields)).encode()
        with socket.create_connection(("127.0.0.1", self.port), timeout=3) as sock:
            sock.settimeout({"login": 910, "prepare": 185}.get(op, 3))
            sock.sendall(struct.pack(">I", len(header)) + header + png)
            with sock.makefile("rb") as f:
                for line in f:
                    event = json.loads(line)
                    if event["type"] == "ERROR":
                        raise RuntimeError("QA " + str(event.get("at")) + " " + event["text"])
                    # Suspend at READY. The caller must explicitly resume this socket with PCM.
                    chunk = yield event
                    if op == "prepare" and event["type"] == "READY":
                        if not chunk:
                            raise RuntimeError("Missing utterance")
                        sock.sendall(struct.pack(">I", len(chunk)) + chunk)
                    elif event["type"] == "NAV_ACTION":
                        if op != "prepare" or not fields.get("navigation") or not chunk:
                            raise RuntimeError("Unexpected navigation")
                        sock.sendall(chunk)

    def single(self, op, **fields):
        (reply,) = self.events(op, **fields)
        return reply

    def authorize(self, identity, on_device_code):
        """The trusted host callback handles the challenge in memory. No credential exports."""
        if self.single("status")["signed"]:
            raise RuntimeError("Already signed in")
        signed = False
        for reply in self.events("login", identity=identity):
            if reply["type"] == "DEVICE":
                on_device_code(reply.pop("code"))
            elif reply["type"] == "SIGNED_IN":
                signed = True
        if not signed or not self.single("status")["personal"]:
            raise RuntimeError("Personal account authorization incomplete")

    def run(self, pcm, *, early=False, navigate=None, followup=None, target_check=None, overlay=False, multi=False):
        """By default no host action is accepted. Opt in with two real PCM clips.

        navigate(action) must validate the pinned QA target and approve each step
        against its own allowlist. It returns a scrubbed same-size PNG, (png, True)
        for the detail page, or None to reject. Details stay out of telemetry.
        The caller's target_check may assert a stricter initial synthetic screen.
        """
        nav = None
        if navigate is not None or followup is not None:
            nav = _Navigation(navigate, followup, target_check)
        if target_check is not None and not callable(target_check):
            raise ValueError("Expected a target verifier")
        if type(multi) is not bool or (multi and not overlay):
            raise ValueError("Multiple tools require overlay mode")
        if type(overlay) is not bool:
            raise ValueError("Expected boolean overlay")
        if overlay and (nav is not None or target_check is None):
            raise ValueError('Expected isolated overlay target')
        return _Utterance(self, bytes(pcm), early=early, nav=nav, target_check=target_check, overlay=overlay, multi=multi)

    def finish(self):
        if self._active is not None:
            self._active.close()
        # STOP acknowledges cancellation before native WebRTC has released its peer.
        deadline = time.monotonic() + 3
        while True:
            try:
                return self.single("finish")
            except RuntimeError as exc:
                if "IllegalStateException" not in str(exc) or time.monotonic() >= deadline:
                    raise
                time.sleep(.05)


class _Navigation:
    _before = {
        "NAV_PCM_RECEIVED": {"READY"},
        "NAV_SPEECH_START": {"NAV_PCM_RECEIVED"},
        "NAV_SPEECH_END": {"NAV_SPEECH_START"},
        "NAV_AUDIO_END": {"NAV_SPEECH_END"},
        "NAV_RTC_AUDIO": {"NAV_SPEECH_START"},
        "NAV_RTC_AUDIO_END": {"NAV_RTC_AUDIO", "NAV_AUDIO_END"},
        "NAV_DETAIL": {"NAV_RTC_AUDIO"},
        "PCM_RECEIVED": {"READY", "NAV_RTC_AUDIO_END", "NAV_DETAIL"},
    }

    def __init__(self, callback, followup, target):
        if not callable(callback) or (target is not None and not callable(target)):
            raise ValueError("Expected a navigation handler")
        if (not isinstance(followup, (bytes, bytearray)) or not 0 < len(followup) <= 2880000
                or len(followup) % 2):
            raise ValueError("Expected second utterance")
        self.callback = callback
        self.followup = bytes(followup)
        self.target = target
        self.reset()

    def reset(self):
        self.step = 0
        self.expect = None
        self.last_packets = None

    @staticmethod
    def dimensions(png):
        if (not isinstance(png, (bytes, bytearray)) or not 33 <= len(png) <= 8388608
                or not png.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR")):
            raise ValueError("Expected a sanitized PNG")
        w,h = struct.unpack(">II", png[16:24])
        if not w or not h or w*h > 8388608:
            raise ValueError("Invalid screen dimensions")
        return w,h

    def verify(self, event, seen):
        kind = event["type"]
        if kind in self._before and (kind in seen or not self._before[kind] <= seen):
            raise RuntimeError("Invalid navigation sequence at " + kind)
        if kind in {"NAV_FRAME", "NAV_REJECTED", "NAV_DETAIL"}:
            if self.expect != kind or event.get("text") != str(self.step):
                raise RuntimeError("Mismatched frame receipt")
            self.expect = None
        if kind in {"NAV_RTC_AUDIO_END", "RTC_AUDIO_END"}:
            stats = re.fullmatch(r"baseline=(\d+) first=(\d+) total=(\d+) delta=(\d+) energy=true frames=(\d+)",
                                 event.get("text", ""))
            if not stats:
                raise RuntimeError("Missing outbound media evidence")
            baseline, first, total, delta, frames = map(int, stats.groups())
            if not (baseline < first <= total and total - baseline == delta and frames > 0):
                raise RuntimeError("Invalid outbound media evidence")
            if kind == "NAV_RTC_AUDIO_END":
                self.last_packets = total
            elif self.last_packets is None or baseline < self.last_packets:
                raise RuntimeError("Overlapping utterance counters")
        if kind in self._before and kind != "PCM_RECEIVED":
            seen.add(kind)

    def response(self, event, seen, shape):
        if ("NAV_RTC_AUDIO" not in seen or "NAV_DETAIL" in seen or self.expect
                or self.step >= 12):
            raise RuntimeError("Unexpected navigation action")
        action = json.loads(event.get("text",""))
        self.step += 1
        if not isinstance(action, dict) or type(action.get("id")) is not int or action.pop("id") != self.step:
            raise RuntimeError("Out of sequence navigation")
        if action.get("kind") == "open":
            name = action.get("name")
            if (set(action) != {"kind","name"} or not isinstance(name, str)
                    or not name.strip() or len(name) > 100 or not name.isprintable()):
                raise RuntimeError("Invalid requested app")
        elif action.get("kind") == "tap":
            if set(action) != {"kind","x","y"} or any(
                    type(action[k]) is not int or not 0 <= action[k] < limit
                    for k,limit in zip(("x","y"),shape)):
                raise RuntimeError("Invalid requested coordinate")
        else:
            raise RuntimeError("Unsupported action")
        reply = self.callback(action)
        detail = False
        if reply is None:
            self.expect = "NAV_REJECTED"
            return struct.pack(">III", self.step, 0, 0)
        if type(reply) is tuple:
            if len(reply) != 2 or type(reply[1]) is not bool:
                raise RuntimeError("Invalid navigation response")
            reply,detail = reply
        if self.dimensions(reply) != shape:
            raise RuntimeError("Screen geometry changed")
        self.expect = "NAV_DETAIL" if detail else "NAV_FRAME"
        pcm = self.followup if detail else b""
        return struct.pack(">III", self.step, len(reply), len(pcm)) + bytes(reply) + pcm


class _Utterance:
    """One held RTC connection per edit. Only the call after prepare can release audio."""

    _after = {
        "CONNECTING": set(),
        "CONNECTED": {"CONNECTING"},
        "SESSION_CREATED": {"CONNECTING"},
        "READY": {"SESSION_CREATED", "CONNECTED"},
        "PCM_RECEIVED": {"READY"},
        "SPEECH_START": {"PCM_RECEIVED"},
        "SPEECH_END": {"SPEECH_START"},
        "AUDIO_END": {"SPEECH_END"},
        "RTC_AUDIO": {"SPEECH_START"},
        "RTC_AUDIO_END": {"RTC_AUDIO", "AUDIO_END"},
        "PANEL_RECEIVED": {"SPEECH_END"},
        "PANEL": {"PANEL_RECEIVED", "RTC_AUDIO_END"},
        "DONE": {"PANEL"},
    }

    def __init__(self, bridge, pcm, *, early=False, nav=None, target_check=None, overlay=False, multi=False):
        self.multi = multi
        self.overlay = overlay
        self.target_check = target_check
        self.nav = nav
        self.early = early
        self.partials = 0
        self.bridge = bridge
        self.pcm = pcm
        self.channel = None
        self.seen = set()
        self.closed = False

    def _forward(self, event, emit):
        kind = event["type"]
        if self.closed:
            raise RuntimeError("Cancelled voice measurement")
        if self.nav:
            self.nav.verify(event,self.seen)
        elif kind.startswith("NAV_"):
            raise RuntimeError("Navigation not enabled")
        if kind == "PANEL_PARTIAL":
            if not self.early or not {"SPEECH_START", "RTC_AUDIO"} <= self.seen or "SPEECH_END" in self.seen:
                raise RuntimeError("Unexpected early command")
            self.partials += 1
            if self.partials > 4:
                raise RuntimeError("Too many early commands")
        if kind in self._after:
            if kind in self.seen or not self._after[kind] <= self.seen:
                raise RuntimeError("Invalid RTC sequence at " + kind)
            self.seen.add(kind)
        emit(dict(event,text="") if kind == "NAV_ACTION" else event)
        if kind in ("CANCELLED", "CONNECT_ERROR", "MEDIA_ERROR", "REMOTE", "VIDEO_ERROR"):
            raise RuntimeError("RTC failure: " + kind)

    def prepare(self, png, emit):
        import liveui
        if self.closed or self.bridge._active is not None:
            raise RuntimeError("Cancelled or already prepared")
        if not 0 < len(self.pcm) <= 2880000 or len(self.pcm) % 2 or not 0 < len(png) <= 8388608:
            raise RuntimeError("Invalid utterance or screenshot")
        if self.nav:
            self.nav.reset()
            self.shape = self.nav.dimensions(png)
        if self.target_check is not None:
            if self.target_check() is False:
                raise RuntimeError("Wrong navigation target")
        else:
            liveui._target()
        if self.closed or self.bridge._active is not None:
            raise RuntimeError("Cancelled during target check")
        self.seen.clear()
        self.partials = 0
        self.png = bytes(png)
        options = {"early":True} if self.early else {}
        if self.overlay:
            options["overlay"] = True
            if self.multi:
                options["multi"] = True
        if self.nav:
            options["navigation"] = True
        self.channel = self.bridge.events("prepare", png=self.png, **options)
        self.bridge._active = self
        try:
            for event in self.channel:
                self._forward(event, emit)
                if event["type"] == "READY":
                    self.expires = time.monotonic() + 29
                    return
            raise RuntimeError("WebRTC closed before READY")
        except BaseException:
            self.close()
            raise

    def __call__(self, png, emit):
        if self.channel is None:
            self.prepare(png, emit)
        try:
            if self.png != png or time.monotonic() >= self.expires:
                raise RuntimeError("Stale WebRTC session")
            if self.target_check is not None:
                if self.target_check() is False:
                    raise RuntimeError("Wrong navigation target")
            elif self.nav:
                import liveui
                liveui._target()
            if self.closed or self.channel is None or time.monotonic() >= self.expires:
                raise RuntimeError("Cancelled or stale before audio")
            channel = self.channel
            outbound = self.pcm
            while True:
                try:
                    event = channel.send(outbound)
                except StopIteration:
                    break
                self._forward(event, emit)
                outbound = None
                if event["type"] == "NAV_ACTION":
                    if self.closed or self.nav is None:
                        raise RuntimeError("Navigation cancelled")
                    outbound = self.nav.response(event, self.seen, self.shape)
                    if self.closed:
                        raise RuntimeError("Navigation cancelled")
            if "DONE" not in self.seen:
                raise RuntimeError("WebRTC closed before DONE")
            # A repeated trial must create a fresh session, even with the same screen.
            self.channel = self.png = None
            self.bridge._active = None
        except BaseException:
            self.close()
            raise

    def close(self):
        self.closed = True
        channel, self.channel = self.channel, None
        self.png = None
        if channel is not None:
            if "DONE" not in self.seen:
                with suppress(OSError, ValueError, RuntimeError):
                    self.bridge.single("stop")
            with suppress(OSError, ValueError):
                channel.close()
            self.bridge._active = None


@contextmanager
def companion():
    import liveui
    liveui._target()
    if liveui.ADB[-1] != ADB[-1]:
        raise RuntimeError("wrong AVD")
    name = "skyqa" + secrets.token_hex(16)
    adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity", "--es", "channel", name)
    port = adb("forward", "tcp:0", "localabstract:" + name)
    sky = Bridge(port)
    opened = False
    try:
        for i in range(35):
            try:
                if sky.single("status")["type"] == "STATUS":
                    opened = True
                    break
            except (OSError, ValueError):
                if i == 34:
                    raise
                time.sleep(.2)
        if not opened:
            raise RuntimeError("QA socket not ready")
        sky.single("hide")
        time.sleep(.65)
        liveui._target()
        yield sky
    finally:
        failed = sys.exc_info()[0] is not None
        try:
            if opened:
                sky.finish()
        except (OSError, ValueError, RuntimeError):
            if not failed:
                raise
        finally:
            cleanup_failed = sys.exc_info()[0] is not None
            try:
                adb("forward", "--remove", "tcp:" + port)
            except (OSError, subprocess.SubprocessError):
                if not (failed or cleanup_failed):
                    raise
