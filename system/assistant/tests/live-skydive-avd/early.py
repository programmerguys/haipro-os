"""In-flight drafts for the empty QA surface only. An early hypothesis never counts as a final command."""
import json
import os
import http.client
from pathlib import Path
import re
import socket
import subprocess
import threading
import time

import measure

HERE = Path(__file__).resolve().parent


def withdrawn(text):
    text = re.sub(r"[\s。！.!?？、，,]+", "", text.casefold())
    return bool(re.fullmatch(r"(?:算了|取消|撤回|放弃|不用了|不用做了|不要做了|不要了|先停一下|先别做了|停止|cancel|discard|undo|close|stop)(?:刚才这个|刚才的|刚才的请求|这个请求|这次操作|吧|不用做了|不要做了|先别做了|不用了|取消|了)*", text))


def recoverable(exc):
    return (isinstance(exc, (http.client.HTTPException, TimeoutError, ConnectionError, ValueError))
            or bool(re.fullmatch(r"CEREBRAS_5\d\d_.*|INCOMPLETE_RESPONSE|CEREBRAS_STREAM_ERROR", str(exc))))


class Voice(measure._Voice):
    def __init__(self, enabled):
        super().__init__(False)
        self.enabled = enabled
        self.ordinal = None
        self.offers = 0
        self.ended = False
        self.done = False
        self.audible = False

    def emit(self, evt):
        with self.condition:
            kind = evt.get('type')
            if self.closed:
                return
            if kind == "RTC_AUDIO":
                self.audible = True
            elif kind == "SPEECH_END":
                self.ended = True
            elif kind == "DONE":
                self.done = True
            elif kind == "PANEL_PARTIAL":
                text = evt.get("text")
                if not self.enabled or not self.audible or self.ended:
                    raise measure.MeasurementError("BAD_DRAFT_SEQUENCE")
                self.offers += 1
                if isinstance(text,str) and withdrawn(text):
                    self.failure = "DRAFT_WITHDRAWN"
                elif isinstance(text, str) and 1 < len(text.strip()) <= 1000:
                    if self.ordinal is None:
                        self.ordinal = self.offers
            elif (self.enabled and self.ordinal and kind == 'PANEL_REJECTED'
                  and evt.get('text') == 'non_write'):
                self.failure = 'DRAFT_WITHDRAWN'
            super().emit(evt)

    def snapshot(self):
        with self.condition:
            return list(self.events)

    def require_live(self):
        with self.condition:
            if self.failure or self.closed:
                raise measure.MeasurementError(self.failure or "SESSION_CLOSED")

    def final(self, speaking):
        text = self.take(timeout=65)
        speaking.result(timeout=18)
        with self.condition:
            self.require_live()
            if not self.done or not self.ended:
                raise measure.MeasurementError("RTC_INCOMPLETE")
            if withdrawn(text):
                raise measure.MeasurementError("DRAFT_WITHDRAWN")
            return text

    def release(self):
        with self.condition:
            self.closed = True
            self.request = None


def _decision(result):
    if result["ok"] is True and result["issue"] == "":
        return ""
    issue = result["issue"]
    if result["ok"] is False and isinstance(issue, str) and re.fullmatch(r"EARLY_[A-Z_]{1,128}", issue):
        return "Draft check: " + issue
    raise ValueError("invalid guard result")


def check(source):
    """A fail-closed supplemental check, in addition to both existing validation steps."""
    try:
        answer = subprocess.run(["node", HERE / "early_guard.cjs"], input=source.encode(),
                                capture_output=True, check=True, timeout=6)
        return _decision(json.loads(answer.stdout))
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError):
        pass
    raise measure.MeasurementError("DRAFT_GUARD_UNAVAILABLE")


class Guard:
    """One TypeScript process per utterance, with a bounded request/response channel."""
    timeout = 6

    def __init__(self, *, surface=None):
        self._env = os.environ.copy()
        self._env.pop("LIVEOS_SURFACE", None)
        if surface:
            self._env["LIVEOS_SURFACE"] = surface
        self._lock = threading.Lock()
        self._channel = self._child = None
        self._sequence = 0

    def __enter__(self):
        if self._child is not None:
            raise RuntimeError("guard already active")
        try:
            self._channel, peer = socket.socketpair()
            with peer:
                self._child = subprocess.Popen(
                    ["node", HERE / "early_guard.cjs", "--worker"],
                    stdin=peer, stdout=peer, stderr=subprocess.DEVNULL,env=self._env)
            # Warm the parser and the binding analysis before any audio arrives.
            if self.check("export default function Desktop(props: unknown) {return null}"):
                raise measure.MeasurementError("DRAFT_GUARD_UNAVAILABLE")
            return self
        except (OSError, subprocess.SubprocessError):
            self._close()
            raise measure.MeasurementError("DRAFT_GUARD_UNAVAILABLE") from None
        except BaseException:
            self._close()
            raise

    def _close(self):
        if self._channel is not None:
            self._channel.close()
            self._channel = None
        if self._child is not None:
            self._child.kill()
            self._child.wait()
            self._child = None

    def __exit__(self, *args):
        with self._lock:
            self._close()

    def check(self, source):
        with self._lock:
            if self._child is None:
                raise measure.MeasurementError("DRAFT_GUARD_UNAVAILABLE")
            if not isinstance(source, str) or len(source) > 48000:
                return "Draft check: EARLY_SOURCE"
            self._sequence += 1
            try:
                frame = json.dumps(dict(id=self._sequence, source=source), ensure_ascii=False)
                deadline = time.monotonic() + self.timeout
                self._channel.settimeout(self.timeout)
                self._channel.sendall(frame.encode() + b"\n")
                data = bytearray()
                while not data.endswith(b"\n"):
                    remaining = deadline - time.monotonic()
                    if remaining <= 0 or len(data) >= 512:
                        raise TimeoutError()
                    self._channel.settimeout(remaining)
                    part = self._channel.recv(512 - len(data))
                    if not part:
                        raise EOFError()
                    data.extend(part)
                result = json.loads(data)
                if type(result["id"]) is not int or result["id"] != self._sequence:
                    raise ValueError("wrong guard response")
                return _decision(result)
            except (EOFError, OSError, ValueError, TypeError, KeyError):
                # A late response must never be applied to the next draft.
                self._close()
                raise measure.MeasurementError("DRAFT_GUARD_UNAVAILABLE") from None

    __call__ = check


def acceleration(report):
    """Keep signed time relative to the final sample. Never relabel a missing measurement as zero."""
    stages = report["versions"]
    events = {}
    for item in report["events"]:
        events.setdefault(item["type"], item)
    start = events["SPEECH_START"]
    end = events["SPEECH_END"]
    if not (events["READY"]["ns"] < events["PCM_RECEIVED"]["ns"] <= start["ns"]
            < end["ns"] <= events["PANEL_RECEIVED"]["ns"] <= events["PANEL"]["ns"]
            <= events["DONE"]["ns"]):
        raise measure.MeasurementError("INCONSISTENT_ORDER")
    outbound = events["RTC_AUDIO_END"]
    if not (outbound.get('energy') and outbound.get('delta',0)>0 and outbound.get('frames',0)>0):
        raise measure.MeasurementError("MISSING_MEDIA_STATS")
    voice_ms = (end['ms'] - start['ms'])
    initial = stages[0]
    first = initial['ms']['visible']
    offers = [e for e in report['events'] if e['type'] == 'PANEL_PARTIAL']
    ordinal = report.get('opening_ordinal') or 1
    partial = offers[ordinal-1] if 1 <= ordinal <= len(offers) else None
    draft = bool(report.get('draft'))
    if draft and not (partial and start['ns'] <= partial['ns'] < end['ns'] and
                      partial["host_ns"] <= report["opening"]["request_ns"] <= initial["dispatch_ns"]):
        raise measure.MeasurementError("BAD_DRAFT_TIMING")
    if not (report["prepare_ns"] < events["READY"]["host_ns"] < report["speak_ns"]
            < events["PCM_RECEIVED"]["host_ns"]):
        raise measure.MeasurementError("MISSING_PRECONNECTION")
    report['speed'] = dict(
        speech_ms=voice_ms,
        first_offer_ms=partial["ms"]-start["ms"] if partial else None,
        first_after_start_ms=round(first+voice_ms,3) if first is not None else None,
        first_after_end_ms=first,
        final_after_end_ms=stages[-1]['ms']['visible'],
        pre_end_frame=bool(draft and first is not None and initial.get("provisional") and first + voice_ms >= 0
                           and not initial.get("before_hot") and first < -report['clock_error_ms']
                           and initial['method']=='android_overlay' and initial['confidence']=='high'),
    )



def validate(raw, checker, pool, deadline, tentative, guard_worker=None):
    """Run timing-independent AST and TS preflights in parallel; join before any publish."""
    import milestones
    inspect = guard_worker if guard_worker is not None else check
    guard = pool.submit(inspect, raw) if tentative else None
    typed = checker(raw, {"event":"desktop"}, deadline)
    source = typed.get("prepared") or raw
    issues = [typed["issue"], milestones.review(source)]
    if guard is not None:
        decision = guard.result(timeout=8)
        if source != raw:
            decision = inspect(source)
        if "EARLY_CLOCK_ZERO" in decision:
            decision += (" A fresh countdown with empty storage must show a positive initial duration and start"
                         " immediately. Use the requested duration or a conventional one for the named tool.")
        if "EARLY_CLOCK_MILLISECONDS" in decision:
            decision += " clock takes seconds, not milliseconds. Pass the calculated seconds directly."
        if "EARLY_WRITE_OUTSIDE_EVENT" in decision:
            decision += (" Remove all saveData writes outside explicit user handlers. "
                         "Never save from a timer callback, render, or effect, even on expiry. Bind writers directly to Action onPress, never pass a writer into your own custom component. "
                         "Just derive the time display from a fixed deadline.")
        issues.append(decision)
    if "TS2503" in typed["issue"]:
        issues.append("Do not use the NodeJS namespace in React Native. Infer the interval type inside useEffect.")
    if any(issues):
        return {"ok":False,"issue":" ".join(s for s in issues if s)}
    return typed
