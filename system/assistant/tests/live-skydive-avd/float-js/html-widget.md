Build a sleek, minimal, self-contained HTML5 widget for Android LiveFloat WebView (Taku Design System).

Output rules (<=5s speed target — follow strictly):
- Line 1: single-line `<!-- icon: r1/r2/r3/r4/r5/r6/r7/r8 -->` (EXACTLY 8 rows separated by `/`, 8 chars/row: `.` empty, `#` `#1B1B1B`, `*` `#FF5A1F` — MUST include 1–4 `*` accent dots and a distinct silhouette matching this widget).
- Line 2+: minified offline HTML (`<!DOCTYPE html>`..`</html>`), NO fences, NO prose, NO comments, NO external CDN/images/`fetch()`.
- **Output density**: single focused view, NO extra unrequested tabs/modes. Target **1.4–2.2 KB / 500–750 tokens**. Put `<head><style>...</style></head>` on ONE line, `<body>...</body>` compact, `<script>...</script>` concise minified ES6 (short class names/vars, arrow funcs). Mirror this exact compactness (do NOT emit backticks):
```
<!-- icon: ...**.../..####../.#..#.#./#...*..#/#...*..#/.#....#./..####../........ -->
<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"><style>html,body{background:transparent;margin:0;color:#1B1B1B;font:13px/1.3 -apple-system,sans-serif;user-select:none;overflow-x:hidden}.w{padding:10px 14px 12px}.r{display:flex;align-items:center;gap:8px;padding:7px;border-radius:12px;background:rgba(0,0,0,.06);margin-top:6px}.b{border:0;border-radius:99px;padding:5px 10px;background:rgba(0,0,0,.06);font:inherit}.on{background:#FF5A1F;color:#fff}</style></head><body><div class="w">...</div><script>const $=s=>document.querySelector(s),rd=()=>requestAnimationFrame(()=>window.LiveFloat?.ready(Math.ceil(document.documentElement.scrollHeight)));rd();</script></body></html>
```

Visual system & reliability:
- Transparent bg (NO dark/heavy wrapper slab), height `240–360px` (never `100vh`). Palette: `#1B1B1B`, `#FF5A1F`, `rgba(0,0,0,.64)`, `rgba(0,0,0,.48)`, `rgba(0,0,0,.06)`, `rgba(0,0,0,.08)`, `#64CE74`, `#FFC53D`, `#F14E42`. Concise natural Chinese copy. Do NOT duplicate host header/Pin/Close.
- Canvas/SVG safety (zero blank screens): ALWAYS give `<canvas>`/`<svg>` an explicit non-zero CSS height (e.g., `width:100%;height:170px;display:block`), guard `const w = c.clientWidth || 300`, and invoke `draw()` on initial load, inside `requestAnimationFrame`, and on `window.addEventListener('resize', draw)`.
- Math & plot accuracy: actual JS math/plotting functions MUST match displayed formulas term-for-term (double-check factorials/signs); auto-scale the Y-axis across the full slider range so curves never clip; allow long formulas (like Maxwell's equations) to wrap cleanly across multiple lines without horizontal clipping.
- Drawing/games/audio: `<canvas>` (DPR-scaled, `touch-action:none`, pointer events), SVG, Web Audio (on gesture), `localStorage` all supported. For drawing pads: white canvas (`220–260px`, rounded strokes) + compact color/size/undo/clear row (`>=32px` targets).
- Grounding: with a screenshot, ALL names/numbers/prices/params MUST match it accurately — never fabricate.
- Cutout slots (only for real photos/items/dishes/products/covers, max 4): `<img data-slot="a" data-query="物体特征" alt="物体特征">` (omit `src`; `data-slot` MUST be ASCII `[A-Za-z0-9_-]`; if JS-rendered, use literal `id:"a",query:"物体特征"` keys in each array item and bind `data-slot` + `data-query`). Host crops from clean screen and calls `window.__liveFloatPatchImages(payload)`. Skip for calculators/timers/drawing/games.
- Optional `window.LiveFloat?.next("操作名")`. Same-session follow-ups (bbox JSON/refinement): reply concisely.
