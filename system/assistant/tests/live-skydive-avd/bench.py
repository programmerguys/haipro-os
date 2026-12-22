"""Run only against mounted synthetic QA content. The two routes never fall back to each other."""
import argparse
from contextlib import nullcontext, closing
import preview
import active_account
import fixture
import os
from pathlib import Path
import bridge
import measure


def local(sky, wav):
    import speech
    recognizer = speech.recognizer()

    def send(_png, emit):
        a = speech.transcribe(recognizer, wav)
        emit(dict(type="SPEECH_END", local_ns=a["speech_end_ns"]))
        emit(dict(type="ASR_FINAL", local_ns=a["asr_final_ns"]))
        if not a["text"].strip():
            raise measure.MeasurementError("NO_ASR_TEXT")
        reply = sky.single("parse", transcript=a["text"])
        if reply["type"] != "LOCAL_PARSE" or reply["text"] != a["text"].strip():
            raise measure.MeasurementError("TRANSCRIPT_MISMATCH")
        print("LOCAL_PARSE", reply["text"], flush=True)
        emit(reply)
    return send


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("audio", type=Path)
    parser.add_argument("--local-asr", action="store_true")
    parser.add_argument("--repeats", type=int, choices=range(1, 6), default=1)
    parser.add_argument("--isolated", action="store_true",
                        help="Temporarily mount the baseline and restore Home even if the session fails")
    parser.add_argument("--stream", action=argparse.BooleanOptionalAction, default=None,
                        help="Stream safe literal previews during agent edits in the isolated fixture")
    args = parser.parse_args()
    if args.stream is None:
        args.stream = args.isolated and not args.local_asr
    if args.stream and not args.isolated:
        parser.error("--stream requires --isolated")
    os.umask(0o077)
    identity = None if args.local_asr else active_account.email()
    if not args.audio.is_file():
        parser.error("Missing audio file")
    with bridge.companion() as sky:
        if args.local_asr:
            send = local(sky, args.audio)
        else:
            if not sky.single("matches", identity=identity)["matches"]:
                raise measure.MeasurementError("PERSONAL_SKYDIVE_LOGIN_REQUIRED")
            send = sky.run(args.audio.read_bytes())
        view = closing(preview.Preview(Path('base/ready.tsx').read_text())) if args.stream else nullcontext()
        with view as renderer:
            setup = fixture.mounted(args.output, renderer) if args.isolated else nullcontext(args.output)
            with setup as output:
                measure.benchmark(output, send, args.repeats, local_asr=args.local_asr, renderer=renderer)


if __name__ == "__main__":
    main()
