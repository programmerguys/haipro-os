"""Measure consecutive visual cuts in one real FrameProbe capture, entirely offline.

Use analyse(folder, versions). Every version names a numbered directory with a
screen.png and supplies dispatch_ns, confirmed_ns, optionally capture_end_ns and
hot_ns, all expressed on the host monotonic clock. Native stamps are diagnostic
only. Only image matches get video timing. A running display can change between
the first frame and the reference, so test errors on *changed* pixels, tolerate
a small unrelated change, and reject ambiguous matches instead of guessing.
"""
from __future__ import annotations

import bisect
import json
from pathlib import Path
import re
import subprocess
import sys


def analyse(folder: Path, versions: list[dict]) -> dict:
    folder = Path(folder).resolve()
    fields = ("dir", "dispatch_ns", "confirmed_ns", "hot_ns", "capture_end_ns")
    clean = [{key: stage.get(key) for key in fields} for stage in versions]
    if not clean:
        raise ValueError("No stages")
    previous = -1
    dirs = set()
    for stage in clean:
        name = stage["dir"]
        if (not isinstance(name, str) or not re.fullmatch(r"[0-9]{1,4}", name)
                or name in dirs or (folder / name).is_symlink()):
            raise ValueError("Invalid stage directory")
        dirs.add(name)
        if (not isinstance(stage["dispatch_ns"], int) or not isinstance(stage["confirmed_ns"], int)
                or not previous < stage["dispatch_ns"] <= stage["confirmed_ns"]):
            raise ValueError("Invalid publication window")
        previous = stage["dispatch_ns"]
    try:
        import numpy
        import PIL.Image
    except ImportError:
        # The speech environment has numpy but not PIL. Only pass timing metadata.
        if Path(sys.executable).resolve() == Path("/usr/bin/python3").resolve():
            raise
        run = subprocess.run(["/usr/bin/python3", "-B", str(Path(__file__).resolve()), str(folder)],
                             input=json.dumps(clean), text=True, capture_output=True,
                             timeout=180, check=True)
        return json.loads(run.stdout)
    return _analyse(folder, clean)


def _analyse(folder, versions):
    import numpy as np
    from PIL import Image
    import frametime as ft
    from overlay_time import stamp as read_stamp

    meta = json.loads((folder / "frametime-capture.json").read_text())
    pre, post = meta["pre"], meta["post"]
    offset = (pre["offset_ns"] + post["offset_ns"]) // 2
    error = (max(pre["error_ns"], post["error_ns"])
             + abs(pre["offset_ns"] - post["offset_ns"]) // 2 + 1_000_000)

    def sample(path):
        if path.is_symlink():
            raise ValueError("Untrusted image reference")
        with Image.open(path) as src:
            return ft._sample(np.asarray(src.convert("RGB").resize((ft.WIDTH, ft.HEIGHT))))

    ref = [sample(folder / "before.png")]
    starts = [v["dispatch_ns"] for v in versions]

    def flat(image):
        # The blank QA host retains the “All apps” affordance at the bottom.
        # Count its return after content first appears, not the original wait.
        return (np.mean(np.std(image[::3, ::3], axis=(0, 1))) < 3 or
                (empty_host and np.count_nonzero(ft._different(image, ref[0])) < 80))

    empty_host = np.mean(np.std(ref[0][:-32], axis=(0, 1))) < 3
    stages, masks = [], []
    for v in versions:
        path = folder / v["dir"] / "screen.png"
        current = sample(path) if path.is_file() else None
        prior = ref[-1]
        ref.append(current)
        delta = ft._different(prior, current) if prior is not None and current is not None else None
        pixels = int(delta.sum()) if delta is not None else 0
        # A few changed glyph edges or compressor noise alone are poor evidence.
        usable = pixels >= 40 and not flat(current)
        masks.append(delta if usable else None)
        stages.append(dict(dir=v["dir"], visible_ns=None, method="unresolved", confidence="none",
                           frame_index=None, png=None, changed_pixels=pixels,
                           hot_ns=v["hot_ns"], upper_bound=None,
                           reason="no_match" if usable else (
                               "missing_reference" if delta is None else
                               "empty_reference" if flat(current) else "no_distinct_pixels")))

    def classify(screen, i):
        mask = masks[i]
        if mask is None:
            return "unknown", None, None
        old, new = ref[i][mask], ref[i+1][mask]
        current = screen[mask]
        # Normalized error saturates at one so a few changed digits are outliers.
        scale = np.max(np.abs(old - new), axis=1)
        def score(target):
            diff = np.max(np.abs(current - target), axis=1)
            return float(np.minimum(1., diff/scale).mean())
        previous, latest = score(old), score(new)
        guess = "pending"
        if latest <= .30 and previous >= .60:
            guess = "new"
        elif previous <= .30 and latest >= .60:
            guess = "old"
        if guess != "pending":
            unexpected = int(np.count_nonzero(ft._different(screen, ref[i+1]) & ~mask))
            if unexpected > max(1500, .35 * len(scale)):
                guess = "pending"
        return guess, round(previous, 4), round(latest, 4)

    def save(raw, path):
        if path.is_symlink():
            raise ValueError("Invalid evidence path")
        Image.fromarray(raw).save(path)
        return str(path.relative_to(folder))

    frames = []
    blanks = []
    reverts = []
    last_stamp = None
    shown = -1
    for idx, recv, raw in ft._decode(folder / "frames.h264", meta["chunks"]):
        stamp = read_stamp(raw, recv, offset, error)
        if stamp is not None and last_stamp is not None and stamp < last_stamp:
            stamp = None
        if stamp is not None:
            last_stamp = stamp
        ns = stamp if stamp is not None else recv
        method = "android_overlay" if stamp is not None else "arrival_upper_bound"
        i = bisect.bisect_right(starts, ns)-1
        row = dict(index=idx, ns=ns, receive_ns=recv, timestamp=method, kind="before", stage=None)
        frames.append(row)
        if i < 0:
            continue
        if stamp is None and last_stamp is not None and last_stamp < starts[i] and i > 0:
            # Receipt alone cannot distinguish a delayed previous screenshot
            # from the next page. Classify only against the new page's pixels.
            row["boundary_uncertain"] = True
        frame = ft._sample(raw)
        row["stage"] = stages[i]["dir"]
        if flat(frame):
            row["kind"] = "empty" if shown < 0 else "blank"
            if shown >= 0:
                if not blanks:
                    save(raw, folder / "stage-first-blank.png")
                blanks.append(idx)
            continue
        kind, old_score, new_score = classify(frame, i)
        row.update(kind=kind, old_error=old_score, new_error=new_score)
        stage = stages[i]
        if kind == "new":
            if stage["visible_ns"] is None:
                path = folder / stage["dir"] / "first-visible.png"
                stage.update(visible_ns=ns, method=method, frame_index=idx, png=save(raw, path),
                             confidence="high" if new_score <= .16 and old_score >= .79 else "medium",
                             upper_bound=stamp is None, reason="matched", old_error=old_score,
                             new_error=new_score, before_hot=bool(
                                 stage["hot_ns"] and ns + error < stage["hot_ns"]))
            shown = i
        elif kind == "old" and shown == i:
            # A visual return to the previous layout, not proof of an OS rollback.
            if not reverts:
                save(raw, folder / "stage-first-reversion.png")
            reverts.append(idx)

    for i, (stage, v) in enumerate(zip(stages, versions)):
        if stage["visible_ns"] is not None:
            continue
        end = v["capture_end_ns"]
        if stage["reason"] == "no_match" and isinstance(end, int) and v["confirmed_ns"] <= end and (
                i+1 == len(starts) or end < starts[i+1]):
            stage.update(visible_ns=end, method="screencap_upper_bound", confidence="medium",
                         png=str(Path(v["dir"]) / "screen.png"), upper_bound=True,
                         reason="distinct_screenshot_only")
    return dict(stages=stages, clock_error_ms=round(error/1e6, 3), offset_ns=offset,
                frame_count=len(frames), frames=frames, blank_frames=len(blanks), blank_indexes=blanks,
                reversions=len(reverts), reversion_indexes=reverts, elapsed_limit=meta.get("elapsed_limit"),
                capture_note=meta.get("note"),
                note="Earliest captured visual match only. Encoder may skip refreshes. "
                     "Only android_overlay uses on-frame time. Other times are upper bounds. "
                     "Blank frames exclude the initial empty state. Reversions are visual candidates.")


if __name__ == "__main__":
    print(json.dumps(analyse(Path(sys.argv[1]), json.load(sys.stdin))))
