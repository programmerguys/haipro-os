"""Zero to running RN. Consume full source checkpoints while the provider is still streaming."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext, ExitStack
from hashlib import sha256
from pathlib import Path
from queue import Queue
import argparse
import json
import os
import time
import re
import select
import active_account
import bridge
import empty_fixture
import early
import liveui
import measure
import milestones
import replay
import stage_frames
import steer
import steer_timing
import ui_agent

now = time.monotonic_ns
HERE = Path(__file__).resolve().parent
BLANK_SCREEN = "aab8cfc217c6aa0da40b71707ffabd338148e59e34106ab40ca95f753437d6da"


class TrialError(RuntimeError):
    pass


def blank(data):
    if sha256(data).hexdigest() != BLANK_SCREEN or liveui.source() != empty_fixture.source():
        raise TrialError("NOT_VERIFIED_BLANK")


def publish(folder, child, code, stage, expected, previous, *, on_commit=None):
    d = folder / stage["dir"]
    if liveui.source() != expected or code == expected:
        raise TrialError("SOURCE_CHANGED_OR_DUPLICATE")
    (d / "ready.tsx").write_text(code)
    stage["sha256"] = measure._sha(code)
    stage["dispatch_ns"] = now()
    try:
        result = measure._publish(replay, child, code)
    except RuntimeError as exc:
        detail=exc.args[0] if exc.args and isinstance(exc.args[0],dict) else {}
        reason=detail.get("reason","unknown")
        if not isinstance(reason,str) or not re.fullmatch("[a-z-]{1,60}",reason):
            reason="unknown"
        stage.update(state="publish_failed",reason=reason)
        raise TrialError("PUBLISH_"+reason) from None
    stage["confirmed_ns"] = now()
    stage["worker_check_ms"] = result.get("checkMs")
    stage["worker_total_ms"] = result.get("elapsedMs")
    c = result["receipt"]
    if previous and (c["buildId"] == previous["buildId"] or c["pidBefore"] != previous["pidAfter"]):
        raise TrialError("INVALID_BUILD_TRANSITION")
    stage.update(build=c["buildId"], pid=c["pidAfter"], segments=c.get("ms"),
                 incremental=bool(c.get("incremental")), state="committed")
    measure._save(d / "receipt.json", c)
    if on_commit is not None:
        on_commit()
    replay.frametime._capture(d / "screen.png")
    stage["capture_end_ns"] = now()
    print("committed", stage["dir"], stage["incremental"], c.get("firstFrameMs"), flush=True)
    return c


def generation(folder, send, pool, report):
    voice = steer.Voice() if report.get("early") else early.Voice(False)
    liveui._target()
    png = (folder / "fixture/mount/screen.png").read_bytes()
    blank(png)
    report["prepare_ns"] = now()
    prepared = pool.submit(send.prepare, png, voice.emit)
    return voice, png, prepared


class DesktopReview:
    """Share the session's pinned checker without granting a draft authority to publish."""
    def __init__(self,child):
        self.child=child
        self.seq=0

    def __call__(self, source, event, deadline):
        if event != {"event":"desktop"} or not ui_agent.source_ok(source):
            raise TrialError("INVALID_REVIEW_REQUEST")
        self.seq+=1
        child=self.child
        if child.poll() is not None:
            raise TrialError("REVIEW_UNAVAILABLE")
        # This worker is serial. No publication or other message is outstanding.
        # A separate property prevents older workers from treating this as a push.
        child.stdin.write(json.dumps(dict(reviewSource=source,id=self.seq),ensure_ascii=False)+"\n")
        child.stdin.flush()
        data=bytearray()
        while not data.endswith(b"\n"):
            remaining=deadline-time.monotonic()
            if remaining<=0 or not select.select([child.stdout],[],[],remaining)[0]:
                raise TrialError("REVIEW_TIMEOUT")
            chunk=os.read(child.stdout.fileno(),65536)
            if not chunk or len(data)+len(chunk)>1024*1024:
                raise TrialError("INVALID_REVIEW_RESULT")
            data.extend(chunk)
        reply=json.loads(data)
        if (not isinstance(reply,dict) or type(reply.get("id")) is not int or reply["id"]!=self.seq
                or type(reply.get("ok")) is not bool or not isinstance(reply.get("issue"),str)
                or reply["ok"]==bool(reply["issue"]) or time.monotonic()>deadline
                or ("prepared" in reply and (not reply["ok"] or not ui_agent.source_ok(reply["prepared"])))):
            raise TrialError("INVALID_REVIEW_RESULT")
        return reply


def stream(folder, sky, input_file, check_from, report, followup=None, *, key=None):
    versions = report["versions"]
    code = empty_fixture.source()
    last = None
    do_checks = check_from is not None
    with ThreadPoolExecutor(max_workers=3) as pool, replay.server(folder) as child, ExitStack() as cleanup:
        check = DesktopReview(child)
        timing = report["generation"]
        if not do_checks:
            send = sky.run(input_file.read_bytes(), early=report.get("early", False))
            cleanup.callback(send.close)
            voice, png, prepared = generation(folder, send, pool, report)
            def release():
                report["events"] = voice.snapshot()
                voice.release()
            cleanup.callback(release)
            system = milestones.instructions()
            if report.get("early"):
                channel = milestones.provider.SpeechConnection()
                cleanup.callback(channel.close)
                guard_worker = cleanup.enter_context(early.Guard())
        base_check = check(code, {"event":"desktop"}, time.monotonic()+18)
        if not base_check["ok"]:
            raise TrialError("BASE_REJECTED")
        with replay.frametime.FrameProbe(folder) as probe:
            snapshot = (folder / "before.png").read_bytes()
            blank(snapshot)
            inbox = Queue(maxsize=9)

            def submit(idx, text, final):
                inbox.put_nowait((idx, text, final, now()))

            if not do_checks:
                prepared.result()
                if png != snapshot:
                    raise TrialError("STALE_VIEW")
                report["events"] = voice.snapshot()
                if report.get("early"):
                    # Overlap the handshake with listening. No prompt is known yet.
                    pool.submit(channel.prepare)
                report["speak_ns"] = probe.mark()

                def audio():
                    try:
                        send(png, voice.emit)
                    except Exception:
                        voice.emit(dict(type="FAILED"))
                        raise
                speaking = pool.submit(audio)
                if report.get("early"):
                    def produce_draft(batch, previous, turn):
                        return steer.generate(key, system, batch, previous, turn,
                                              on_delta=lambda _: voice.require_live(), channel=channel)

                    def validate_draft(candidate):
                        return early.validate(candidate.text, check, pool, time.monotonic()+12,
                                              True, guard_worker=guard_worker)

                    def confirm():
                        text = voice.final(speaking)
                        report.update(request_sha=measure._sha(text), request_chars=len(text),
                                      events=voice.snapshot())
                        print("RTC verified",len(text),flush=True)

                    def dispatch(stage, candidate):
                        nonlocal last, code
                        stage["dir"] = f"{len(versions)+1:02d}"
                        (folder / stage["dir"]).mkdir(mode=0o700)
                        last = publish(folder,child,candidate,stage,code,last)
                        code = candidate
                        versions.append(stage)

                    try:
                        steer.drive(voice,pool,produce_draft,validate_draft,dispatch,confirm,report)
                    except BaseException:
                        send.close()
                        raise
                    if not versions or report["final_sha256"]!=measure._sha(code):
                        raise TrialError("FINAL_SOURCE_NOT_ACTIVE")
                    if not versions[-1]["final"]:
                        # Final validation selected the exact signed TSX already on screen.
                        versions[-1]["confirmed_same"] = True
                        versions[-1]["final"] = True
                    report["opening_ordinal"] = voice.ordinal
                    report["opening"] = report["turns"][0].copy()
                    report["draft"] = bool(versions[0].get("provisional"))
                    timing.update(report["turns"][-1])
                    producer = None
                    inbox.put_nowait(None)
                else:
                    request = voice.final(speaking)
                    report.update(draft=False, events=voice.snapshot(),request_sha=measure._sha(request),
                                  request_chars=len(request))
                    first_timing = report["opening"] = {}
                    submit(1,milestones.first(key,request,first_timing,time.monotonic()+32,system),False)
                    producer = None
                    def produce(previous):
                        try:
                            milestones.generate(key,request,lambda i,s,last: submit(i+1,s,last),
                                                timing,time.monotonic()+50,system,previous)
                        finally:
                            inbox.put_nowait(None)
            else:
                import device_checks
                previous = json.loads((check_from / "summary.json").read_text())
                if not previous.get("ok") or not previous.get('restored') or previous["mode"] != "live":
                    raise TrialError("INVALID_TEST_SOURCE")
                if not 1 <= len(previous["versions"]) <= 5:
                    raise TrialError("INVALID_REPLAY_LENGTH")
                for v in previous["versions"]:
                    if not re.fullmatch(r"0[1-5]", v["dir"]):
                        raise TrialError("INVALID_REPLAY_DIR")
                    text = (check_from / v["dir"] / "ready.tsx").read_text()
                    if v["sha256"] != measure._sha(text):
                        raise TrialError("REPLAY_SOURCE_DRIFT")
                    submit(int(v["dir"]), text, v["final"] and not followup)
                if followup:
                    evidence = json.loads((followup/"proof.json").read_text())
                    revised = (followup/"ready.tsx").read_text()
                    if (evidence["original"]!=measure._sha(text) or evidence["sha256"]!=measure._sha(revised)
                            or len(previous["versions"])>3):
                        raise TrialError("BAD_REVIEW_LINEAGE")
                    report["review_of"]=evidence["original"]
                    submit(4, revised, True)
                inbox.put_nowait(None)
                report["mark_ns"] = probe.mark()
            trace = None
            while True:
                value = inbox.get(timeout=55)
                if value is None:
                    break
                idx, raw, final, arrived = value
                stage = dict(dir=f"{idx:02d}", source_ns=arrived, final=final, state="checking")
                d = folder / stage["dir"]
                d.mkdir(mode=0o700)
                (d / "candidate.tsx").write_text(raw)
                report["received"].append(stage)
                stage["check_ns"] = now()
                passed = early.validate(raw,check,pool,time.monotonic()+12,False)
                if not passed["ok"] and not do_checks:
                    repair_log = stage["repair"] = {"stage":idx}
                    raw = milestones.repair(key,request,raw,passed["issue"],repair_log,time.monotonic()+28,system)
                    (d/"repaired.tsx").write_text(raw)
                    passed = early.validate(raw,check,pool,time.monotonic()+12,False)
                stage["checked_ns"] = now()
                if not passed["ok"]:
                    stage["state"] = "rejected"
                    if idx==1 or final or do_checks:
                        raise TrialError("CHECKPOINT_REJECTED")
                    continue
                candidate = passed.get("prepared") or raw
                if not ui_agent.source_ok(candidate):
                    raise TrialError("INVALID_SOURCE")
                if do_checks and candidate != raw:
                    raise TrialError("REPLAY_CHECK_CHANGED_SOURCE")
                stage["normalized"] = raw != candidate
                stage["stream_open_at_dispatch"] = idx>1 and not do_checks and "completion_ns" not in timing
                if not do_checks:
                    voice.require_live()
                last = publish(folder,child,candidate,stage,code,last)
                code = candidate
                versions.append(stage)
                if not do_checks and idx==1:
                    producer = pool.submit(produce,candidate)
                measure._save(folder / 'summary.json', report)
                if do_checks and len(versions)==1:
                    trace = device_checks.first(d)
                if do_checks and final:
                    report["interaction"] = device_checks.continuity(d, trace, modes=report.get("check_actions") != "timer")
            if not do_checks and producer is not None:
                producer.result()
            if not versions or not versions[-1]["final"]:
                raise TrialError("INCOMPLETE_PROGRESSIVE_RUN")
            probe.finish(last)
            offset = (probe.sync1["offset_ns"]+probe.sync2["offset_ns"])//2
            for v in versions:
                matches = [m for m in probe.logmarks if m["build"]==v["build"] and m["recv_ns"]>=v["dispatch_ns"]]
                if matches:
                    v["hot_ns"] = matches[-1]["wall_ns"] - offset
            if not do_checks:
                end = next(x for x in report["events"] if x['type']=='SPEECH_END')
                report["speech_end_ns"] = end["ms"]*1000000-offset
                calls = report.get("turns") or [report["opening"], timing]
                ends = [t["completion_ns"] for t in calls if "completion_ns" in t]
                ends.extend(s["repair"]["completion_ns"] for s in report["received"] if "repair" in s)
                report["model_end_ms"] = measure._ms(max(ends), report["speech_end_ns"])
            report["phase"] = "captured"


def analyse(folder, report):
    versions = report["versions"]
    analysis = stage_frames.analyse(folder, versions)
    measure._save(folder / 'stages.json', analysis)
    report["clock_error_ms"] = analysis["clock_error_ms"]
    if report['mode']=='live':
        for version, visual in zip(versions, analysis["stages"], strict=True):
            origin=report["speech_end_ns"]
            version["ms"] = {name:measure._ms(version.get(name+"_ns"), origin)
                             for name in ("source","dispatch","hot","confirmed")}
            version["ms"]["visible"]=measure._ms(visual.get("visible_ns"),origin)
            version["method"]=visual["method"]
            version["confidence"]=visual["confidence"]
            version["before_hot"]=bool(visual.get("before_hot"))
            print(version["dir"], version["ms"], version["method"], visual["confidence"], flush=True)
        report["visual_continuity"] = not (analysis["blank_frames"] or analysis["reversions"] or analysis["elapsed_limit"]
                                               or analysis.get("capture_note"))
        early.acceleration(report)
        if "final_validated_ns" in report:
            report["speed"]["final_validated_after_end_ms"] = measure._ms(
                report["final_validated_ns"], report["speech_end_ns"])
        if (versions[0]["ms"]["visible"] is None or versions[-1]["ms"]["visible"] is None
                or analysis["elapsed_limit"] or analysis["reversions"]):
            raise TrialError("UNVERIFIED_DISPLAY")
        print("speed", report["speed"], flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("folder", type=Path)
    inputs = ap.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--voice", type=Path)
    inputs.add_argument("--check-from", type=Path)
    ap.add_argument("--followup",type=Path,help="Optional separately generated review patch after exact replay")
    ap.add_argument("--early",action="store_true",help="Enable ordered steering and independent signed publication during live speech")
    ap.add_argument("--check-actions", choices=("timer","timer-and-modes"),
                    help="Replay: timer covers start, pause, +1 and reset. Default also tests mode switching.")
    args = ap.parse_args()
    if args.check_actions and not args.check_from:
        ap.error("--check-actions requires --check-from")
    if args.early and not args.voice:
        ap.error("--early requires live voice")
    if args.followup and (not args.check_from or Path.cwd() not in args.followup.resolve().parents):
        ap.error("followup must be an isolated revision of check-from")
    os.umask(0o077)
    out = args.folder.resolve()
    if Path.cwd() not in out.parents or out.exists():
        raise TrialError("NEW_FOLDER_REQUIRED")
    liveui._target()
    if args.voice:
        if not args.voice.is_file() or not 0 < args.voice.stat().st_size <= 2880000:
            raise TrialError("INVALID_AUDIO")
        identity = active_account.email()
    elif Path.cwd() not in args.check_from.resolve().parents:
        raise TrialError("INVALID_REPLAY")
    report = dict(ok=False, restored=False, early=args.early, mode="live" if args.voice else "checks",
                  phase="mount", versions=[], received=[], generation={})
    if args.check_from:
        report["check_actions"] = args.check_actions or "timer-and-modes"
    try:
        with (bridge.companion() if args.voice else nullcontext()) as sky:
            if sky and not sky.single("matches",identity=identity)["matches"]:
                raise TrialError("PERSONAL_ACCOUNT_REQUIRED")
            key = None
            if sky:
                # Finish credential lookup before displacing the original desktop,
                # and before the compiler/test workers consume additional memory.
                import cerebras_edit
                key = cerebras_edit.connect()
            with empty_fixture.mounted(out):
                report["phase"]="testing"
                try:
                    stream(out, sky, args.voice, args.check_from, report, args.followup, key=key)
                finally:
                    measure._save(out / "summary.json", report)
                report["phase"]="restore"
            report["restored"]=True
        report["phase"]="analysis"
        analyse(out, report)
        report.update(ok=True, phase="complete")
        if report.get("turns"):
            stats = steer_timing.analyze(report)
            measure._save(out/"steering.json",stats)
            print("steer",stats["overlap_count"],"overlap(s)",stats["issues"],flush=True)
    except Exception as err:
        report["ok"] = False
        category = str(err) if isinstance(err, (TrialError, measure.MeasurementError, milestones.InvalidStream)) else type(err).__name__
        if report.get("turns") and report["turns"][-1].get("http_status"):
            category = "MODEL_HTTP_" + str(report["turns"][-1]["http_status"])
        report['error'] = category
        print("incomplete", category, [(Path(f.filename).name,f.lineno) for f in __import__('traceback').extract_tb(err.__traceback__)[-5:]], flush=True)
        raise SystemExit(1) from None
    finally:
        if out.exists():
            if (out/'fixture/restore/screen.png').exists():
                report["restored"] = True
            measure._save(out/"summary.json", report)


if __name__=="__main__":
    main()

