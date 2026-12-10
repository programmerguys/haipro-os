# Fusion design board

The design board and clickable prototype for phone Fusion Mode (2026-12-10), kept here as the visual source the
engineering spec's section 2 was read from, and as the generator of the QA reference frames in
[`frames/`](frames/INDEX.md). Values that code uses live in `spec/fusion/tokens.json`, not here.

| File | What it is |
| --- | --- |
| `src/board.src.html`, `board.src.css`, `board.src.js` | The board: sections 01–06, the Pixel 9 prototype, Light / Dark |
| `src/build.py` | Inlines the design system's fonts and icons and writes `out/fusion-board/board.html` |
| `src/shoot.mjs` | Headless Chrome screenshot over the DevTools protocol (Node 22+, no npm dependencies) |
| `src/export-frames.mjs` | Writes the 24 frames × 2 appearances into `frames/` |

## Rebuild and export

```sh
# 1. Build the single-file board. FUSION_DS_ASSETS is the design system package's skill/taku-design-system/assets
#    directory (fonts, icons, brand kit). The output inlines its fonts, so it stays under the ignored out/.
FUSION_DS_ASSETS=/path/to/design-system/skill/taku-design-system/assets python3 docs/fusion/board/src/build.py

# 2. Export the reference frames (about 3 minutes; CHROME=… if Chrome is not in /Applications).
node docs/fusion/board/src/export-frames.mjs                 # all 48
node docs/fusion/board/src/export-frames.mjs --only=run,e2   # some
```

URL modes of the built board: `?view=play` (prototype), `?theme=dark`, `?export=1|2|3` (the three posters), and
`?frame=<id>&theme=<light|dark>` (one screen alone at 412 × 917 dp, the mode the exporter uses; an unknown id lists
the known ones). Frame ids are the keys of `F` in `board.src.js`.

Animated states (the sweeping line, the keys popping in) are captured 1.6 s after load, when every entrance has
finished. The dark appearance is a proposal: the design system defines light only.
