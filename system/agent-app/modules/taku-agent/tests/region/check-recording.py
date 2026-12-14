#!/usr/bin/env python3
"""Offline continuity check for a light Feed on a darker wallpaper. No ADB or screenshots retained."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess


def trace(path, band, threshold):
    # Decode every captured frame without CFR duplication. Exclude wallpaper controls and Android bars.
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    args = ["ffmpeg", "-v", "error", "-nostdin", "-i", str(path), "-map", "0:v:0",
            "-vf", "scale=360:808,format=gray", "-fps_mode", "passthrough", "-f", "rawvideo", "-"]
    rows = []
    with subprocess.Popen(args, stdout=subprocess.PIPE) as stream:
        while True:
            frame = stream.stdout.read(360 * 808)
            if not frame:
                break
            if len(frame) != 360 * 808:
                raise ValueError("partial frame")
            body = frame[360 * band[0]:360 * band[1]]
            rows.append(len(body.translate(None, bytes(range(threshold, 256)))))
        if stream.wait() or not rows:
            raise ValueError(f"cannot decode {path.name}")
    return {"file": path.name, "sha256": digest, "frames": len(rows), "darkPixels": rows,
            "missing": [i for i, count in enumerate(rows) if count < 25]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("video", type=Path, nargs="+")
    parser.add_argument("--band", nargs=2, type=int, default=(56, 628))
    parser.add_argument("--threshold", type=int, default=90)
    options = parser.parse_args()
    if not (0 <= options.band[0] < options.band[1] <= 808 and 0 < options.threshold < 256):
        parser.error("bad bounds")
    traces = [trace(path, options.band, options.threshold) for path in options.video]
    print(json.dumps({"band": options.band, "threshold": options.threshold, "traces": traces}, indent=2))
    raise SystemExit(1 if any(item["missing"] for item in traces) else 0)
