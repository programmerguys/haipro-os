# SPDX-License-Identifier: Apache-2.0
"""Side-by-side audit sheet for QA ②: a reference frame from docs/fusion/board/frames/ next to a device screenshot.

    python3 -B flavors/haipro/fusion/tools/audit_sheet.py REF.png SHOT.png -o SHEET.png
        [--crop-dp LEFT,TOP,WIDTH,HEIGHT] [--width PX] [--grid-dp 8] [--labels "画板,真机"]

Both images are scaled to the same width (``--width``, default the reference's) and placed left and right with a
label strip above each. ``--crop-dp`` cuts the same dp region out of both first (each image's own density is
derived from its width over 412 dp, so a 2× board export and a 2.625× device shot line up); ``--grid-dp`` draws a
faint grid every N dp over both so offsets can be read off. Needs Pillow.
"""

from __future__ import annotations

import argparse
import sys
from typing import Any, Optional, Sequence, Tuple

FRAME_DP = 412.0


def _crop(image: Any, crop_dp: Optional[Tuple[float, float, float, float]]) -> Any:
    if not crop_dp:
        return image
    scale = image.size[0] / FRAME_DP
    left, top, width, height = crop_dp
    return image.crop((round(left * scale), round(top * scale), round((left + width) * scale), round((top + height) * scale)))


def _grid(image: Any, every_px: float) -> Any:
    from PIL import ImageDraw

    if every_px < 4:
        return image
    layer = image.convert("RGBA")
    overlay = ImageDraw.Draw(layer, "RGBA")
    x = 0.0
    while x < layer.size[0]:
        overlay.line([(round(x), 0), (round(x), layer.size[1])], fill=(255, 0, 128, 60))
        x += every_px
    y = 0.0
    while y < layer.size[1]:
        overlay.line([(0, round(y)), (layer.size[0], round(y))], fill=(255, 0, 128, 60))
        y += every_px
    return layer.convert("RGB")


def build_sheet(reference: Any, shot: Any, *, width: Optional[int] = None,
                crop_dp: Optional[Tuple[float, float, float, float]] = None, grid_dp: float = 0,
                labels: Tuple[str, str] = ("reference", "device")) -> Any:
    from PIL import Image, ImageDraw

    panels = []
    for image in (reference.convert("RGB"), shot.convert("RGB")):
        cropped = _crop(image, crop_dp)
        panels.append(cropped)
    target = width or panels[0].size[0]
    span_dp = crop_dp[2] if crop_dp else FRAME_DP
    scaled = []
    for panel in panels:
        height = max(1, round(panel.size[1] * target / panel.size[0]))
        resized = panel.resize((target, height), Image.LANCZOS)
        if grid_dp:
            resized = _grid(resized, grid_dp * target / span_dp)
        scaled.append(resized)
    label_h, gap = 40, 24
    sheet_h = label_h + max(p.size[1] for p in scaled)
    sheet = Image.new("RGB", (target * 2 + gap * 3, sheet_h + gap * 2), (245, 245, 245))
    draw = ImageDraw.Draw(sheet)
    for i, (panel, label) in enumerate(zip(scaled, labels)):
        x = gap + i * (target + gap)
        draw.text((x, gap), label, fill=(20, 20, 20))
        sheet.paste(panel, (x, gap + label_h))
    return sheet


def _box(text: Optional[str]) -> Optional[Tuple[float, float, float, float]]:
    if not text:
        return None
    parts = [float(v) for v in text.split(",")]
    if len(parts) != 4 or parts[2] <= 0 or parts[3] <= 0:
        raise argparse.ArgumentTypeError("--crop-dp is LEFT,TOP,WIDTH,HEIGHT with a positive size")
    return parts[0], parts[1], parts[2], parts[3]


def main(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(prog="audit_sheet", description="Reference frame vs device screenshot sheet")
    parser.add_argument("reference")
    parser.add_argument("shot")
    parser.add_argument("-o", "--out", required=True)
    parser.add_argument("--crop-dp", type=_box)
    parser.add_argument("--width", type=int)
    parser.add_argument("--grid-dp", type=float, default=0)
    parser.add_argument("--labels", default="reference,device")
    ns = parser.parse_args(list(argv))
    try:
        from PIL import Image
    except ImportError:
        print("error: audit_sheet needs Pillow (python3 -m pip install pillow)", file=sys.stderr)
        return 2
    labels = (ns.labels.split(",") + ["", ""])[:2]
    with Image.open(ns.reference) as reference, Image.open(ns.shot) as shot:
        sheet = build_sheet(reference, shot, width=ns.width, crop_dp=ns.crop_dp, grid_dp=ns.grid_dp,
                            labels=(labels[0], labels[1]))
    sheet.save(ns.out)
    print(ns.out)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
