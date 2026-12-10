# SPDX-License-Identifier: Apache-2.0
"""Pixel probe for the Fusion notch on a device screenshot (contract 2.6 geometry, QA ② measurements).

    python3 -B flavors/haipro/fusion/tools/probe.py SHOT.png [--density 2.625] [--cx PX --cy PX] [--threshold 40]

Everything is placed from the camera cutout centre (cx, cy) in pixels. Without ``--cx``/``--cy`` the probe uses the
screen's horizontal centre and half of a ``--status-bar-dp`` (default 36 dp) status bar — a guess; pass the real
centre from ``DisplayCutout`` (``dumpsys display`` / ``dumpsys window``) for measurements that count.

Expected (dp, relative to the camera centre): line left = cx − 38, top = cy + 15, 76 × 2; halo centred at
(cx, cy + 17), 76 × 10; one-line hint centred on cx, top = cy − 18, height 70, text centre cy + 28; line window
104 × 24 at (cx − 52, cy + 6).

Output is JSON: the expected rectangles in px, the colour sampled at each (centre pixel and mean), and the measured
line: the bounding box of pixels inside the line window that differ from the window's border colour by more than
``--threshold`` (sum of channel differences), in px and dp, with its mean colour. ``line.found`` is false when
nothing differs.
"""

from __future__ import annotations

import argparse
import json
import sys
from typing import Any, Dict, List, Optional, Sequence, Tuple

DENSITY = 2.625
STATUS_BAR_DP = 36.0

# name -> (left, top, width, height) in dp relative to the camera centre (contract 2.6).
RECTS_DP: Dict[str, Tuple[float, float, float, float]] = {
    "line": (-38.0, 15.0, 76.0, 2.0),
    "halo": (-38.0, 12.0, 76.0, 10.0),
    "hint": (-92.0, -18.0, 184.0, 70.0),
    "hintText": (-60.0, 18.0, 120.0, 20.0),
    "window": (-52.0, 6.0, 104.0, 24.0),
}


def rect_px(name: str, cx: float, cy: float, density: float) -> Tuple[int, int, int, int]:
    left, top, width, height = RECTS_DP[name]
    return (round(cx + left * density), round(cy + top * density), max(1, round(width * density)), max(1, round(height * density)))


def _hex(rgb: Sequence[float]) -> str:
    return "#" + "".join(f"{max(0, min(255, round(v))):02X}" for v in rgb[:3])


def _pixels(image: Any, box: Tuple[int, int, int, int]) -> List[Tuple[int, ...]]:
    left, top, width, height = box
    w, h = image.size
    out = []
    for y in range(max(0, top), min(h, top + height)):
        for x in range(max(0, left), min(w, left + width)):
            out.append(image.getpixel((x, y)))
    return out


def _mean(pixels: List[Tuple[int, ...]]) -> Optional[List[float]]:
    if not pixels:
        return None
    return [sum(p[i] for p in pixels) / len(pixels) for i in range(3)]


def measure_line(image: Any, window: Tuple[int, int, int, int], threshold: int) -> Dict[str, Any]:
    left, top, width, height = window
    w, h = image.size
    border = [image.getpixel((x, y)) for x in range(max(0, left), min(w, left + width)) for y in (top, top + height - 1)
              if 0 <= y < h]
    background = _mean(border) or [0, 0, 0]
    xs, ys, hits = [], [], []
    for y in range(max(0, top), min(h, top + height)):
        for x in range(max(0, left), min(w, left + width)):
            p = image.getpixel((x, y))
            if sum(abs(p[i] - background[i]) for i in range(3)) > threshold:
                xs.append(x)
                ys.append(y)
                hits.append(p)
    if not hits:
        return {"found": False, "background": _hex(background)}
    box = (min(xs), min(ys), max(xs) - min(xs) + 1, max(ys) - min(ys) + 1)
    return {"found": True, "background": _hex(background), "px": dict(zip(("left", "top", "width", "height"), box)),
            "mean": _hex(_mean(hits) or background), "pixels": len(hits)}


def probe(image: Any, *, density: float = DENSITY, cx: Optional[float] = None, cy: Optional[float] = None,
          status_bar_dp: float = STATUS_BAR_DP, threshold: int = 40) -> Dict[str, Any]:
    image = image.convert("RGB")
    width, height = image.size
    guessed = cx is None or cy is None
    cx = width / 2 if cx is None else cx
    cy = status_bar_dp * density / 2 if cy is None else cy
    report: Dict[str, Any] = {"size": [width, height], "density": density, "camera": {"cx": cx, "cy": cy, "guessed": guessed},
                              "rects": {}}
    for name in RECTS_DP:
        box = rect_px(name, cx, cy, density)
        centre = (min(width - 1, max(0, box[0] + box[2] // 2)), min(height - 1, max(0, box[1] + box[3] // 2)))
        report["rects"][name] = {"px": dict(zip(("left", "top", "width", "height"), box)),
                                 "centre": _hex(image.getpixel(centre)), "mean": _hex(_mean(_pixels(image, box)) or [0, 0, 0])}
    line = measure_line(image, rect_px("window", cx, cy, density), threshold)
    if line["found"]:
        px = line["px"]
        line["dp"] = {"left": round((px["left"] - cx) / density, 2), "top": round((px["top"] - cy) / density, 2),
                      "width": round(px["width"] / density, 2), "height": round(px["height"] / density, 2)}
    report["line"] = line
    return report


def main(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(prog="probe", description="Measure the Fusion notch line on a screenshot (contract 2.6)")
    parser.add_argument("shot")
    parser.add_argument("--density", type=float, default=DENSITY)
    parser.add_argument("--cx", type=float)
    parser.add_argument("--cy", type=float)
    parser.add_argument("--status-bar-dp", type=float, default=STATUS_BAR_DP)
    parser.add_argument("--threshold", type=int, default=40)
    ns = parser.parse_args(list(argv))
    try:
        from PIL import Image
    except ImportError:
        print("error: probe needs Pillow (python3 -m pip install pillow)", file=sys.stderr)
        return 2
    with Image.open(ns.shot) as image:
        report = probe(image, density=ns.density, cx=ns.cx, cy=ns.cy, status_bar_dp=ns.status_bar_dp, threshold=ns.threshold)
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
