# Fusion reference frames

QA route ② (visual fidelity and restraint) compares Pixel 9 screenshots against these frames. Each frame is one
phone screen of the design board, alone, at 412 × 917 dp and device scale 2.625 (1082 × 2407 px), in both
appearances: `<frame>-light.png` and `<frame>-dark.png`. Regenerate them with [`../README.md`](../README.md).

Numbers in the frames are the board's. Where the engineering spec overrides the board (notch card radius 40, line
corner radius 1; see `spec/fusion/tokens.json` `meta.notes`), the spec wins and the frame is off by that value.
The notch in these frames is the board's drawing: on the phone the APK lane draws only the line and its halo under
the camera, never the black plate or the eyes (spec D2).

| Frame | What it shows | Module / PR | Spec |
| --- | --- | --- | --- |
| `run` | Task running outside its chat: 2 px orange line with halo under the notch, nothing else | 01 · FM-1 | 1.4, 2.4, 2.7.1 |
| `needs` | "Needs you": the notch grows one line of the source's words and two buttons (Approve / Reject) | 01 · FM-1 | 1.4, 2.4, 2.8 R11 |
| `done` | Done: the line lit at full width (green flash settled to orange), waiting for a tap | 01 · FM-1 | 2.7.2 |
| `open` | Tapped the lit notch: the reply card opens in place, at most a third of the screen | 01 · FM-1 | 1.4 `Card`, 2.4 |
| `a1` | Side key held in a chat app: the app stays, not dimmed | 02 · FM-2 | 2.7.4 |
| `a2` | The input bar with the screen as a removable reference tag, voice wave and send key | 02 · FM-2 | 2.4 (input bar, reference tag) |
| `a3` | The answer lands in the notch as a card with follow-up actions | 02 · FM-2 | 1.4 `Card` |
| `a4` | After an action: a one-line hint with a check, back to idle after 1.8 s | 02 · FM-2 | 2.4 (hint), 2.5 |
| `b1` | Asking for a reply in a focused field: reference tag marked writable | 03 · FM-3 | 2.7.3 |
| `b2` | Draft bubble above the field: dashed frame, Insert / Rewrite | 03 · FM-3 | 2.4 (draft), 2.7.3 |
| `b3` | Inserted: the text is in the field, hint "inserted · check before sending" | 03 · FM-3 | 2.7.3 |
| `b4` | The user sent it themselves | 03 · FM-3 | 2.8 R7 |
| `c1` | Text selected in a browser: the dark action bar on the right edge | 04 · FM-4 | 2.4 (selection bar) |
| `c2` | Saved from the bar: hint "saved" | 04 · FM-4 | 2.4 (hint) |
| `c3` | The system share sheet with Taku | 04 · FM-4 | D5 |
| `c4` | The share card: preview, "what should it do", destinations with Save as primary | 04 · FM-4 | 2.4 (share card) |
| `d1` | −1 page, Chat tab, with the run strip on top | 05 · FM-5 | 2.4 (−1 page, run strip, tabs) |
| `d2` | −1 page, Apps tab | 05 · FM-5 | 2.4 (apps) |
| `d3` | −1 page, Saved tab (Notebook screenshots merged with Fusion saves) | 05 · FM-5 | 2.4 (saved), D4 |
| `d4` | −1 page, Settings tab: counters, rules, budget | 05 · FM-5 | 2.4 (settings) |
| `e1` | Hold on Home: only the two arcs (Cancel / Keep talking) | 06 · FM-6A | 2.4 (arcs) |
| `e2` | Hold in an app: the five round keys above the arcs, Save armed, recommendation dot | 06 · FM-6A | 2.4 (wheel keys) |
| `e3` | Home with the Mac Agent fleet widget | 06 · FM-6B | 2.4 (fleet widget) |
| `e4` | −1 page opened from the widget, run strip expanded | 06 · FM-6B / FM-5 | 2.4 (run strip) |
