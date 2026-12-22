"""Offline-instrumented Android Home benchmark for a bounded MDX generation loop.

From the isolated skydive-loop directory use the README environment and
    "$P" -Bu "$SKY/loop_home.py" new-directory --plan /absolute/cases.json
The SDK receives one call to loop_home per case. Only its returned source
can be published. No manual substitutions, additional evaluations or retries.
"""
from __future__ import annotations

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import re
import time

import agent_loop
import journey as j
import mdx_screen
from oneshot_home import fingerprint, model_event, write
import oneshot_timing
import ui_agent

SECOND = 1_000_000_000
MAX_CALLS = 3


def load_plan(path):
    if not path.is_absolute() or not path.is_file():
        raise ValueError("ABSOLUTE_PLAN_REQUIRED")
    raw = path.read_bytes()
    cases = json.loads(raw)
    if (not isinstance(cases, list) or not cases or
            any(not isinstance(c, dict) or not isinstance(c.get("id"), str) or
                not re.fullmatch("[a-z]+", c["id"]) or
                not isinstance(c.get("request"), str) or not c["request"].strip()
                for c in cases) or len({c["id"] for c in cases}) != len(cases)):
        raise ValueError("INVALID_BENCHMARK_PLAN")
    return raw, cases


def wait_between(starts, requests):
    if not starts:
        return
    target = starts[-1] + 40 * SECOND
    # Reserve an entire three-call attempt before starting the clock. A pair
    # of adjacent three-call bursts 40 s apart could exceed five per minute.
    if len(requests) >= 3:
        target = max(target, requests[-3] + 60 * SECOND + SECOND // 4)
    remaining = target - time.monotonic_ns()
    if remaining > 0:
        time.sleep(remaining / SECOND)


def elapsed(start, end):
    if type(start) is int and type(end) is int and end >= start:
        return round((end - start) / 1_000_000, 3)
    return None


def summarize(folder, trial):
    rounds = trial["rounds"]
    if not rounds:
        return
    first, last = rounds[0]["times"], rounds[-1]["times"]
    events = {key: first.get(key) for key in ("start_ns", "request_ns", "first_code_ns")}
    events.update({key: last.get(key) for key in ("completion_ns", "check_ns")})
    trial["events"] = events
    stage = trial.get("stage")
    if not stage or not stage.get("capture_ready"):
        stage = None
    timing = oneshot_timing.measure(folder, stage, events)
    # Wall window includes previous compile/check pauses. Count only actual
    # request intervals as model time and retain the separate wall window.
    timing["model_window_ms"] = timing["model_ms"]
    costs = [r["model_ms"] for r in rounds]
    timing["model_ms"] = round(sum(costs), 3) if None not in costs else None
    lead = elapsed(first.get("start_ns"), first.get("request_ns"))
    timing["first_from_request_ms"] = (
        round(timing["first_ms"] - lead, 3)
        if lead is not None and timing["first_ms"] is not None and lead <= timing["first_ms"] else None
    )
    trial["timing"] = timing


def execute(root, cases, key, report):
    starts, requests = [], []
    with j.replay.server(root) as worker:
        editor = mdx_screen.MDXModel(ui_agent, key)
        verify = j.live.DesktopReview(worker)

        def check(code, event, deadline):
            # DesktopReview only accepts the host kind, not the owner's input.
            return verify(code, {"event": "desktop"}, deadline)

        previous = None
        base = j.liveui.source()
        if not check(base, {"event": "desktop"}, time.monotonic() + 15)["ok"]:
            raise RuntimeError("BASE_PRECHECK")

        for index, case in enumerate(cases, 1):
            wait_between(starts, requests)
            if 'guides' in report and report['guides'] != {k:fingerprint(v) for k,v in agent_loop.prompts().items()}:
                raise RuntimeError("BENCHMARK_PROMPT_CHANGED")
            name = f"{index:02d}"
            folder = root / name
            folder.mkdir(mode=0o700)
            trial = {"case": case["id"], "dir": name, "load": os.getloadavg(), "rounds": []}
            report["trials"].append(trial)
            event = model_event(case)

            def save():
                write(folder / "report.json", trial)
                write(root / "summary.json", report)

            def observe(row, times, mdx, issue):
                number = len(trial["rounds"]) + 1
                if number > MAX_CALLS or times.get("calls", 1) != 1:
                    raise AssertionError("UNEXPECTED_CALL_COUNT")
                # Preserve event snapshots even if the next round reuses a dict.
                entry = {"round": number, "row": dict(row), "times": dict(times),
                         "issue": issue, "model_ms": elapsed(times.get("request_ns"), times.get("completion_ns"))}
                trial["rounds"].append(entry)
                # A failed connection may lack provider telemetry. Count the
                # observed attempt conservatively for pacing, never for timing.
                requests.append(times.get("request_ns") or time.monotonic_ns())
                if row.get('action')=='design':
                    (folder / "artwork.mdx").write_text(mdx)
                    entry["artwork_sha"]=fingerprint(mdx)
                elif mdx is not None:
                    filename = f"round-{number}.mdx"
                    (folder / filename).write_bytes(mdx.encode("utf-8"))
                    entry.update(mdx=filename, mdx_sha=fingerprint(mdx))
                save()

            print("case", name, case["id"], flush=True)
            try:
                with j.replay.frametime.FrameProbe(folder, max_seconds=65) as monitor:
                    with closing(ui_agent.provider.SpeechConnection()) as channel:
                        channel.prepare()
                        trial["mark_ns"] = monitor.mark()
                        result = editor.loop_home(event, check, current=lambda: True,
                                                  observe=observe, channel=channel)
                    trial["stop"] = result.stop
                    trial["calls"] = len(trial["rounds"])
                    if not trial["rounds"]:
                        raise RuntimeError("MISSING_LOOP_EVIDENCE")
                    starts.append(trial["rounds"][0]["times"]["start_ns"])
                    if result.source is not None:
                        chosen = next((r for r in reversed(trial["rounds"]) if r["row"].get("accepted")), None)
                        if (not chosen or result.stop not in ("accepted", "retained")
                                or "mdx" not in chosen or not result.source):
                            raise RuntimeError("INCONSISTENT_LOOP_RECEIPT")
                        trial["published_round"] = chosen["round"]
                        os.link(folder / chosen["mdx"], folder / "ready.mdx")
                        stage = {"dir": name, "state": "checked"}
                        trial["stage"] = stage
                        save()
                        receipt = j.live.publish(root, worker, result.source, stage, base, previous)
                        previous, base = receipt, result.source
                        time.sleep(.35)
                        monitor.finish(receipt)
                        offset = (monitor.sync1["offset_ns"] + monitor.sync2["offset_ns"]) // 2
                        matches = [m for m in monitor.logmarks
                                   if m["build"] == stage["build"] and m["recv_ns"] >= stage["dispatch_ns"]]
                        if matches:
                            stage["hot_ns"] = matches[-1]["wall_ns"] - offset
                        ref = folder / name
                        ref.mkdir(mode=0o700)
                        os.link(folder / "screen.png", ref / "screen.png")
                        stage["capture_ready"] = True
            finally:
                try:
                    summarize(folder, trial)
                finally:
                    save()
            timing = trial["timing"]
            print("result", trial["case"], trial["stop"], trial["calls"],
                  timing["first_ms"], timing["method"], timing["confidence"], flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--plan", type=Path, required=True)
    args = parser.parse_args()
    raw, cases = load_plan(args.plan)
    root = args.directory.resolve()
    if root.parent != Path.cwd() or root.exists() or j.liveui.ADB[-2:] != ["-s", "emulator-5588"]:
        raise ValueError("INVALID_QA_TARGET")
    if not callable(getattr(mdx_screen.MDXModel, "loop_home", None)):
        raise RuntimeError("LOOP_HOME_UNAVAILABLE")
    j.liveui._target()
    guides = agent_loop.prompts()
    report = {"model": ui_agent.provider.MODEL, "quality": "loop", "restored": False,
              "complete": False, "guides": {k:fingerprint(v) for k,v in guides.items()},
              "plan_sha": fingerprint(raw.decode("utf-8")), "trials": []}
    import cerebras_edit
    key = cerebras_edit.connect()
    with j.fixture.mounted(root, empty=True, journey=True):
        try:
            for role, guide in guides.items():
                (root / (role + ".md")).write_bytes(guide.encode("utf-8"))
            (root / "plan.json").write_bytes(raw)
            execute(root, cases, key, report)
            report["complete"] = len(cases) == len(report["trials"])
        finally:
            write(root / "summary.json", report)
    # The fixture writes the final restoration result after its own cut.
    if not json.loads((root / "summary.json").read_text()).get("restored"):
        raise RuntimeError("HOME_RESTORE_UNCONFIRMED")
    print("restored and finished", flush=True)


if __name__ == "__main__":
    os.umask(0o077)
    main()
