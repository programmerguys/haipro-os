#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-5 visual audit, off-device (QA ②): renders the -1 page on the web with the design board's content and compares
# it with the reference frames d1–d4 and e4 (docs/fusion/board/frames), Light and Dark.
#
#   (in system/agent-app)  npx expo start --web --localhost --port 8083      # leave it running
#   flavors/haipro/fusion/demo/fm5-shots.sh [OUT_DIR]                        # default: out/fusion-fm5-shots
#
# For each frame and theme it writes OUT_DIR/<frame>-<theme>.png (1081 × 2407, the frames' own size) and prints how
# far each part's rectangle is from the board's (dp). The board's rectangles below were measured from the board's
# DOM, the page's are measured from the page's DOM (`data-testid`), so the comparison does not depend on fonts being
# rasterised alike. With Pillow it also writes OUT_DIR/<frame>-<theme>-pair.png: frame, page, difference.
#
# The page is the real FusionPageView (src/fusion/page/shots/FusionPageShot.tsx); only the chat itself is absent
# (it is the app's AgentChatScreen and needs the phone). Nothing in the app routes to the shot: this script adds a
# one-line route file for the run and removes it again. Needs Node 22+ and Chrome (CHROME=… to point at one).
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
OUT="${1:-$REPO/out/fusion-fm5-shots}"
WEB="${FM5_WEB:-http://localhost:8083}"
ROUTE="$REPO/system/agent-app/src/app/fm5.tsx"
SHOOT="$REPO/docs/fusion/board/src/shoot.mjs"
mkdir -p "$OUT"
made_route=0
if [ ! -e "$ROUTE" ]; then
  printf "export {default} from '../fusion/page/shots/FusionPageShot';\n" > "$ROUTE"
  made_route=1
fi
cleanup() { [ "$made_route" = 0 ] || rm -f "$ROUTE"; }
trap cleanup EXIT
curl -fsS -o /dev/null --max-time 5 "$WEB/" || { echo "no web server at $WEB: start it in system/agent-app (see the top of this script)" >&2; exit 1; }

# Every element with a test id, as [left, top, width, height] in dp; shoot.mjs prints it back as `ready`.
RECTS='document.documentElement.dataset.ready = JSON.stringify(Object.fromEntries([...document.querySelectorAll("[data-testid]")].map(e => { const r = e.getBoundingClientRect(); return [e.dataset.testid, [+r.left.toFixed(2), +r.top.toFixed(2), +r.width.toFixed(2), +r.height.toFixed(2)]]; })))'
for frame in d1 d2 d3 d4 e4; do
  for theme in light dark; do
    SHOOT_TMP="$OUT" node "$SHOOT" "$WEB/fm5?frame=$frame&theme=$theme" "$OUT/$frame-$theme.png" --w=412 --h=917 --scale=2.625 --wait=2500 --timeout=240000 \
      "--eval=$RECTS" > "$OUT/$frame-$theme.json"
  done
done

python3 -B - "$OUT" "$REPO/docs/fusion/board/frames" <<'PY'
import json, pathlib, sys
out, frames = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
# The board's rectangles (dp, both themes alike): the page's parts as measured from the board's DOM.
STRIP2 = {"fusion-run-strip": [16, 62, 380, 96], "rows": [[22, 66, 368, 44], [22, 110, 368, 44]],
          "tabs": [[20, 174, 91.5, 36], [113.5, 174, 91.5, 36], [207, 174, 91.5, 36], [300.5, 174, 91.5, 36]]}
BOARD = {
    "d1": STRIP2,
    "d2": {**STRIP2, "apps": [[16, 281.19, 186, 129.19], [210, 281.19, 186, 129.19], [16, 418.38, 186, 129.19], [210, 418.38, 186, 129.19],
                               [16, 555.56, 186, 129.19], [210, 555.56, 186, 129.19]]},
    "d3": {**STRIP2, "saved": [[16, 335.19, 380, 91.09], [16, 434.28, 380, 69.34], [16, 511.63, 380, 69.34], [16, 588.97, 380, 69.34]]},
    "d4": {**STRIP2, "fusion-metric-released": [16, 232, 186, 78.3], "fusion-metric-silenced": [210, 232, 186, 78.3],
           "fusion-group-rules": [16, 320.3, 380, 202.98], "fusion-group-notch": [16, 533.28, 380, 167.59]},
    "e4": {"fusion-run-strip": [16, 62, 380, 228], "rows": [[22, 66 + 44 * i, 368, 44] for i in range(5)],
           "tabs": [[20, 306, 91.5, 36], [113.5, 306, 91.5, 36], [207, 306, 91.5, 36], [300.5, 306, 91.5, 36]]},
}
GROUPS = {"rows": lambda k: k.startswith("fusion-run-row-"), "apps": lambda k: k.startswith("fusion-app-"),
          "saved": lambda k: k.startswith("fusion-saved-") and k.count("-") >= 3 and not k.startswith(("fusion-saved-open-", "fusion-saved-search", "fusion-saved-clear", "fusion-saved-retry"))}
TABS = ["fusion-tab-chat", "fusion-tab-apps", "fusion-tab-saved", "fusion-tab-settings"]
worst, failed = 0.0, 0
for frame, parts in BOARD.items():
    for theme in ("light", "dark"):
        answer = json.loads((out / f"{frame}-{theme}.json").read_text())
        got = json.loads(answer.get("ready") or "{}")
        problems = [f"console: {e}" for e in answer.get("errors", [])][:3]
        for name, want in parts.items():
            if name == "tabs": pairs = list(zip(want, [got.get(k) for k in TABS]))
            elif name in GROUPS: pairs = list(zip(want, [v for k, v in got.items() if GROUPS[name](k)] + [None] * len(want)))
            else: pairs = [(want, got.get(name))]
            for index, (ref, mine) in enumerate(pairs):
                if mine is None: problems.append(f"{name}[{index}]: not on the page"); continue
                delta = [round(mine[i] - ref[i], 2) for i in range(4)]
                worst = max(worst, max(abs(d) for d in delta))
                if max(abs(d) for d in delta) > 1: problems.append(f"{name}[{index}]: board {ref}, page {mine}, off by {delta}")
        failed += bool(problems)
        print(f"{frame}-{theme}: " + ("matches the board" if not problems else "; ".join(problems)))
print(f"largest difference: {worst:.2f} dp (tolerance 1 dp)")
try:
    from PIL import Image, ImageChops
    for frame in BOARD:
        for theme in ("light", "dark"):
            ref = Image.open(frames / f"{frame}-{theme}.png").convert("RGB"); page = Image.open(out / f"{frame}-{theme}.png").convert("RGB")
            w, h = min(ref.width, page.width), min(ref.height, page.height)
            ref, page = ref.crop((0, 0, w, h)), page.crop((0, 0, w, h))
            sheet = Image.new("RGB", (w * 3 + 40, h), (128, 128, 128))
            sheet.paste(ref, (0, 0)); sheet.paste(page, (w + 20, 0)); sheet.paste(ImageChops.difference(ref, page).point(lambda v: min(255, v * 4)), (2 * w + 40, 0))
            sheet.save(out / f"{frame}-{theme}-pair.png")
    print(f"pairs (frame | page | difference ×4): {out}/<frame>-<theme>-pair.png")
except ImportError:
    print("Pillow is not installed: no side-by-side sheets")
sys.exit(1 if failed else 0)
PY
