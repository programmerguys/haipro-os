"""Time one spoken edit of the already mounted QA desktop. No device work at import."""

from __future__ import annotations

from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
import hashlib
import readability
import viewport
import json
import os
import re
from pathlib import Path
import threading
import time

now = time.monotonic_ns
MODEL = "gpt-oss-120b"


class MeasurementError(RuntimeError):
    """Fixed status codes only. External exceptions may include input or credentials."""


def _save(path, value):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    tmp.replace(path)


def _sha(text):
    return hashlib.sha256(text.encode()).hexdigest()


def _ms(end, start):
    return round((end - start) / 1e6, 3) if end is not None and start is not None else None


class _Voice:
    """Keep the request in memory. An Android event can precede its host callback."""

    def __init__(self, local):
        self.local = local
        self.condition = threading.Condition()
        self.events = []
        self.request = None
        self.failure = None
        self.closed = False

    def emit(self, evt):
        received = now()
        with self.condition:
            if self.closed:
                return
            kind = evt.get("type")
            if not isinstance(kind, str) or not kind.isidentifier() or len(kind) > 40:
                kind = "OTHER"
            item = dict(type=kind, host_ns=received)
            for key in ("ms", "ns"):
                if type(evt.get(key)) is int:
                    item[key] = evt[key]
            if kind == "RTC_AUDIO_END":
                data = re.fullmatch(r"baseline=(\d+) first=(\d+) total=(\d+) delta=(\d+) energy=true frames=(\d+)", evt.get("text", ""))
                if data:
                    item.update(zip(("baseline", "first", "packets", "delta", "frames"), map(int, data.groups())))
                    item["energy"] = True
            if self.local and kind in {"SPEECH_END", "ASR_FINAL"}:
                item["local_ns"] = int(evt["local_ns"])
            if kind == ("LOCAL_PARSE" if self.local else "PANEL"):
                text = evt.get("text")
                if self.request is not None:
                    self.failure = "MULTIPLE_PANELS"
                elif not isinstance(text, str) or not text.strip() or len(text) > 1000:
                    self.failure = "INVALID_PANEL"
                else:
                    self.request = text
                    item["chars"] = len(text)
            elif kind in {"FAIL", "ERROR", "FAILED", "CANCELLED"}:
                self.failure = "VOICE_" + kind
            self.events.append(item)
            self.condition.notify_all()

    def take(self, timeout=5):
        with self.condition:
            def ready():
                return self.failure or (self.request and any(e["type"] == "SPEECH_END" for e in self.events))
            if not ready():
                self.condition.wait_for(ready, timeout=timeout)
            if self.failure:
                raise MeasurementError(self.failure)
            if not self.request:
                raise MeasurementError("NO_PANEL")
            if not ready():
                raise MeasurementError("NO_SPEECH_END")
            return self.request


def _timings(record, pre, post):
    # elapsedRealtimeNanos is only comparable *within* the Android process.
    # Map Android wall time to host monotonic time just as frametime.analyse does.
    events = {}
    for event in record["events"]:
        events.setdefault(event["type"], event)
    offset = (pre["offset_ns"] + post["offset_ns"]) // 2
    def host(name):
        wall = events.get(name, {}).get("ms")
        return wall * 1_000_000 - offset if wall is not None else None

    def device(end, start):
        return _ms(events.get(end, {}).get("ns"), events.get(start, {}).get("ns"))

    def total(name):
        values = [row[name] for row in record.get("rounds", []) if name in row]
        return sum(values) if values else None

    t = record["host"]
    local = record["path"] == "zipformer-parser"
    speech = events.get("SPEECH_END", {}).get("local_ns") if local else host("SPEECH_END")
    panel = host("LOCAL_PARSE" if local else "PANEL")
    parsed = events.get("LOCAL_PARSE", {}).get("host_ns")
    final = events.get("ASR_FINAL", {}).get("local_ns")
    publish, edit = t.get("publish_ns"), t.get("edit_ns")
    frames = record.get("frames", {})
    visible = frames.get("visible_ns") if record.get("committed") else None
    hot = frames.get("hot_frame_ns") if record.get("committed") else None
    record["clock"] = dict(offset_ns=offset, pre=pre, post=post,
                           error_ms=round((max(pre["error_ns"], post["error_ns"])
                                          + abs(pre["offset_ns"]-post["offset_ns"])//2 + 1_000_000)/1e6, 3),
                           speech_end_host_ns=speech, panel_host_ns=panel)
    margin = int(record["clock"]["error_ms"] * 1e6)
    # A cache write is not a frame. Require both an acknowledged update and an
    # actual screen timestamp before the signed cut for a preview attribution.
    written = [row["sent_ns"] for row in record.get("stream", []) if row.get("sent_ns")]
    preview = (visible and hot and visible + margin < hot and written
               and min(written) <= visible + margin and frames.get("visible_method") == "android_overlay")
    return dict(
        connect=device("CONNECTED","CONNECTING"),
        audio_ready=device("READY","CONNECTED"),
        preconnected_before_speech=device("SPEECH_START","READY"),
        pcm_to_speech=device("SPEECH_START","PCM_RECEIVED"),
        speech=device("SPEECH_END", "SPEECH_START"),
        local_asr=_ms(final, speech),
        local_parser_roundtrip=_ms(parsed, final),
        local_end_to_parser=_ms(parsed, speech),
        speech_end_to_panel_received=device("PANEL_RECEIVED", "SPEECH_END"),
        panel_received_to_panel=device("PANEL", "PANEL_RECEIVED"),
        speech_end_to_panel=device("PANEL", "SPEECH_END"),
        panel_to_editor=_ms(edit, panel),
        host_panel_to_editor=_ms(edit, events.get("PANEL", {}).get("host_ns")),
        speech_end_to_editor=_ms(edit, speech),
        editor=_ms(t.get("edited_ns"), edit),
        model=total("model_ms"),
        editor_checks=total("check_ms"),
        preflight=record.get("checkMs"),
        build=record.get("receipt", {}).get("ms", {}).get("build"),
        publish_to_hot=_ms(hot, publish),
        publish_to_visible=_ms(visible, publish) if visible and publish and visible >= publish else None,
        visible_before_publish=_ms(publish, visible) if visible and publish and visible < publish else None,
        speech_end_to_preview=_ms(visible,speech) if preview else None,
        speech_end_to_first_edit=_ms((record.get('stream') or [{}])[0].get('source_ns'),speech),
        publish_to_confirmed=_ms(t.get("confirmed_ns"), publish),
        speech_end_to_hot=_ms(hot, speech),
        speech_end_to_visible=_ms(visible, speech),
        speech_end_to_confirmed=_ms(t.get("confirmed_ns"), speech),
    )


def _publish(replay, child, code):
    result = replay.submit(child, code)
    receipt = result["receipt"]
    if not (receipt.get("status") == "COMMITTED" and receipt.get("outcome") == "cut"
            and receipt.get("buildId") and receipt["buildId"] == receipt.get("activeBuildId")
            and receipt.get("pidBefore") and receipt["pidBefore"] == receipt.get("pidAfter")
            and replay.liveui.source() == code):
        raise MeasurementError("HOT_CUT_NOT_CONFIRMED")
    return result


def _trial(folder, replay, child, editor, event, base, send_voice, record, renderer=None):
    folder.mkdir(mode=0o700)
    voice = _Voice(record["path"] == "zipformer-parser")
    t = record["host"] = {}
    record.update(ok=False, model=MODEL, base_sha256=_sha(base), events=voice.events, phase="capture")
    probe = None
    mounted = renderer.source if renderer else base

    def current():
        return child.poll() is None and replay.liveui.source() == mounted

    def speak():
        try:
            send_voice(png, voice.emit)
        except Exception:
            voice.emit({"type":"FAILED"})
            raise
        finally:
            t["returned_ns"] = now()

    try:
        with ExitStack() as stack:
            pool = stack.enter_context(ThreadPoolExecutor(max_workers=1))
            setup = None
            if not voice.local and hasattr(send_voice, "prepare"):
                record["phase"] = "preconnect"
                replay.liveui._target()
                replay.liveui._capture(folder / "rtc.png")
                png = (folder / "rtc.png").read_bytes()
                t["prepare_ns"] = now()
                if not current() or png != Path("base/screen.png").read_bytes():
                    raise MeasurementError("RTC_UNEXPECTED_INPUT")
                setup = pool.submit(send_voice.prepare, png, voice.emit)

            # Start the RTC handshake while Home is being inspected. Do not release audio
            # into a session prepared with an obsolete view or an unverified target.
            event = dict(event, context={**event["context"], **viewport.snapshot(replay.liveui, mounted)})
            probe = stack.enter_context(replay.frametime.FrameProbe(folder))
            picture = (folder / "before.png").read_bytes()
            if setup:
                setup.result()
                if png != picture:
                    raise MeasurementError("RTC_STALE_SCREEN")
            png = picture
            if not current():
                raise MeasurementError("BASE_CHANGED")
            kit = (replay.liveui.APP / "src/livekit/core.tsx").read_text()
            palette = re.search(r"export const dark = [^{]*\{[^}]*surface: '(#[0-9a-fA-F]{6})'", kit)
            background = palette.group(1) if palette and "<Surface" in base and "theme=" not in base else None
            if renderer:
                stack.enter_context(renderer.sending(replay.liveui, editor.model, record, current,
                                                     lambda: voice.request or "", background))
            record["phase"] = "voice"
            _save(folder / "result.json", record)
            t["voice_ns"] = probe.mark()
            # The provider runs as soon as the authenticated PANEL is received. We
            # still demand DONE and successful stream validation before publishing.
            speaking = pool.submit(speak)
            request = voice.take(timeout=65)
            record["phase"] = "edit"
            t["edit_ns"] = now()
            feedback = readability.review(base, request, background) if background else None
            result = editor.run(event, work=folder, is_current=current, existing=base, request=request,
                                review=feedback)
            t["edited_ns"] = now()
            speaking.result(timeout=20)
            if voice.failure:
                raise MeasurementError(voice.failure)
            record.update(stop=result.stop, rounds=result.rounds)
            code = result.source
            if result.stop != "accepted" or not code or code == base or not current():
                raise MeasurementError("EDIT_NOT_ACCEPTED")
            record["sha256"] = _sha(code)
            (folder/"ready.tsx").write_text(code)
            if feedback and feedback(code):
                raise MeasurementError("VISIBLE_CONTRAST_RECHECK_FAILED")
            record["phase"] = "publish"
            t["publish_ns"] = now() if renderer else probe.mark()
            result = _publish(replay, child, code)
            t["confirmed_ns"] = now()
            record.update(committed=True, receipt=result["receipt"], checkMs=result.get("checkMs"),
                          elapsedMs=result.get("elapsedMs"))
            record["phase"] = "frames"
            _save(folder / "result.json", record)
            frames = probe.finish(result["receipt"])
            record["frames"] = {k: v for k, v in frames.items() if k != "frames"}
            if not frames.get("visible_ns") or not frames.get("changed"):
                raise MeasurementError("NO_VISIBLE_CHANGE")
            if frames["visible_ns"] < t["publish_ns"]:
                updates = record.get("stream", [])
                if not any(row.get("sent_ns") and row["sent_ns"] <= frames["visible_ns"] +
                           frames["clock_error_ms"] * 1e6 for row in updates):
                    raise MeasurementError("EARLY_FRAME")
            if renderer and frames.get("hot_frame_ns") is None:
                raise MeasurementError("MISSING_HOT_FRAME")
            record["frames"]["reverted"] = any(
                row["ns"] > frames["visible_ns"] and row["kind"] in ("old","black","white","flat")
                for row in frames["frames"]
            )
            if record["frames"]["reverted"]:
                raise MeasurementError("PREVIEW_REVERTED")
            record.update(ok=True, phase="complete")
            return code
    except BaseException as exc:
        record["ok"] = False
        if hasattr(send_voice, "close"):
            send_voice.close()
        record["error"] = str(exc) if isinstance(exc, MeasurementError) else type(exc).__name__
        t["failed_ns"] = now()
        if probe is not None and not (folder / "after.png").exists() and isinstance(exc, Exception):
            try:
                replay.liveui._target()
                replay.liveui._capture(folder / "failure.png")
            except Exception as capture_error:
                record["failure_capture_error"] = type(capture_error).__name__
        raise
    finally:
        with voice.condition:
            voice.closed = True
            voice.request = None
        if probe is not None and hasattr(probe, "sync1"):
            post = getattr(probe, "sync2", None)
            record["clock_calibrated_after"] = post is not None
            record["ms"] = _timings(record, probe.sync1, post or probe.sync1)
        _save(folder / "result.json", record)


def benchmark(folder: Path, send_voice, repeats=1, *, local_asr=False, renderer=None):
    """Caller mounts cwd/base/ready.tsx and restores it after the last trial."""
    if type(repeats) is not int or repeats < 1:
        raise ValueError("repeats must be a positive integer")
    folder = Path(folder).resolve()
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    if any((folder / name).exists() for name in ("summary.json", "01", "startup.json", "worker.log")):
        raise FileExistsError("Choose a new measurement folder")
    summary = dict(requested=repeats, trials=[], ok=False, phase="setup")
    try:
        import replay
        import flow
        import cerebras_edit

        base = Path("base/ready.tsx").read_text(encoding="utf-8")
        mounted = renderer.source if renderer else base
        if replay.liveui.source() != mounted or (renderer and base != renderer.base):
            raise MeasurementError("BASE_NOT_MOUNTED")
        path = Path("base/event.json")
        inputs = json.loads(path.read_text()) if path.is_file() else {}
        event = flow.event_for(dict(answers=inputs.get("answers", []), desktopRequested=True))
        event["event"] = "desktop"
        summary["phase"] = "worker"
        with replay.server(folder) as child:
            summary["phase"] = "editor"
            with _editor(flow, cerebras_edit) as editor:
                start = now()
                if not editor.checker(base, event, time.monotonic() + 15)["ok"]:
                    raise MeasurementError("BASE_CHECK_FAILED")
                summary["warm_checker_ms"] = _ms(now(), start)
                for i in range(repeats):
                    if i:
                        summary["phase"] = "reset"
                        if replay.liveui.source() != code:
                            raise MeasurementError("BASE_CHANGED")
                        _publish(replay, child, mounted)
                        time.sleep(0.65)
                    summary["phase"] = "trial"
                    trial = {"folder": f"{i+1:02d}", "path": "zipformer-parser" if local_asr else "skydive-webrtc"}
                    summary["trials"].append(trial)
                    code = _trial(folder / trial["folder"], replay, child, editor, event, base,
                                  send_voice, trial, renderer)
                    print(trial["folder"], trial["frames"]["visible_method"], trial["ms"], flush=True)
                    _save(folder / "summary.json", summary)
        summary.update(ok=True, phase="complete")
        return summary
    except Exception as exc:
        summary["error"] = str(exc) if isinstance(exc, MeasurementError) else type(exc).__name__
        raise MeasurementError(summary["phase"] + "_" + summary["error"]) from None
    finally:
        _save(folder / "summary.json", summary)


def _editor(flow, cerebras_edit):
    read, write = os.pipe()
    try:
        with os.fdopen(write, "wb") as pipe:
            pipe.write(cerebras_edit.connect().encode("ascii") + b"\n")
    except BaseException:
        os.close(read)
        raise
    return flow.edit_session(MODEL, read)
