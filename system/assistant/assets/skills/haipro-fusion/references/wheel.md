# The hold wheel (`fusion/wheel/*`, FM-6A)

While the user holds the system navigation handle inside an app, the hold page shows its two arcs (Cancel, Keep
talking) and, above them, five round keys on the same circle. Sliding to a key turns it dark; releasing on it runs
it. A finger that never rises to the keys behaves exactly as before: release sends, Cancel cancels.

| Key (`holdKey`) | Caption | Releasing on it |
| --- | --- | --- |
| `ask` | 问这一屏 | sends what was said, as a plain release does; the message names this invocation, so the gateway attaches this screen by its own rule (the composer's screenshot switch) |
| `shot` | 截图 | the same send today (see "Not yet") |
| `rec` | 总结这页 / 帮我回复 / 解释一下 | sends the shown item's instruction, plus what was said if anything, once |
| `save` | 收藏 | stops the recording, sends nothing, one notch line: not available yet |
| `tr` | 翻译 | stops the recording, drops what was said, sends nothing, one notch line: not available yet |

Where it appears is policy, not code: `fusion.wheel.layout` answers `none`, `base`, `web` or `mail` from where the
hold happens, and `fusion.wheel.params` gives each layout its five keys (`ask,shot,rec,save,tr`, left to right),
its default recommended item (`baseRec`, `webRec`, `mailRec`: `summary`, `reply` or `explain`) and
`recommendWaitMs`. Built in: Taku's desktop → `none` (only the two arcs), any app → `base`. Only holds from the
navigation handle (`source: "system"`) get a wheel; Home's own bottom entry and a hold over a scanned menu never do.
The layout is read once when the hold begins and does not change under the finger.

The recommended key shows its layout's default item. The model may only change which item that one key shows, and
only if its answer arrives within `recommendWaitMs` (400 ms) and names a known item. It never moves a key, never
runs anything, and nothing explains the choice on screen.

The wheel makes no sound and no vibration.

## Agent parity

- `content://org.agentos.agent.home-assistant`, `fusion/state` → `wheel`:
  `{installed, surface, hold, lastRelease, policy}`.
  - `surface`: `home` or `app`: where a hold starting now would be.
  - `hold`: null, or `{gestureId, layout, keys: [five ids], surface, rec: {item, default, phase}}` while a finger
    is down on a wheel. `phase` is `default` (nothing was asked), `waiting`, `recommended`, `timedout` or `failed`.
  - `lastRelease`: null, or `{gestureId, key, item, result, atMs}`; `result` is `sent`, `stopped` or `failed`.
  - `policy`: the sequence numbers of the two tables in force.
- `assistant/get` (same provider): `holdKey` is the key under the finger right now, or null; `holdZone` is the arc.
- `fusion/act` with `part: "wheel"` reads; it never runs a key:
  - `action: "layout"`, optional `surface`, `package`, `hasField`, `hasSelection` → the wheel a hold would get
    there: `{layout: "none"}` or `{layout, keys, rec, recommendWaitMs}`.
  - `action: "keys"`, `width`, `height` (the screen in px) → `{keys: [{index, x, y}], keyRadius, hitRadius,
    centerX, centerY, arcReach}`: where each key is, for a replayed gesture to aim at.
  - `action: "recommend"`, `app`, `title`, `text` (at least one; text ≤ 700 code points) → `{item, default, phase,
    elapsedMs, waitMs}`: one recommendation asked now and judged by the hold's own rule.
- `fusion/wheel/recommend` (broker action; `content call --uri content://org.agentos.assistant.open-access --method <action> --arg '<json>'`):
  `{layout, candidates: [item…], default, app?, title?, text?, waitMs?}` → `{item, confidence}` or
  `{item: null, reason}` with `reason` `timeout`, `unavailable`, `busy`, `unsure` or `failed`. Only the app name,
  the window title and at most 700 code points of page text; never a picture. `FUSION_ARGUMENT_INVALID` for
  anything else in the request.

## Working the wheel like a finger

The Agent uses the same path as the navigation handle: `gesture/event` on the Home provider (see the
`taku-open-access` skill for the protocol and its error codes).

1. `gesture/event {"action":"prepare","id":"<8–128 chars>","source":"system","time":<device uptime ms>}`.
2. Open the hold page so it activates the hold:
   `am start -n org.agentos.agent/org.agentos.agent.home.assistant.AssistantOverlayActivity --es mode voice --es gestureId <id>`.
3. `gesture/event {"action":"move","id":…,"sequence":n,"time":…,"x":…,"y":…,"width":W,"height":H}` towards a key
   position from `fusion/act keys`; read `assistant/get` `holdKey` to see which key the finger is on.
4. `{"action":"end",…}` releases on it; `{"action":"cancel",…}` ends the hold and sends nothing.

`flavors/haipro/fusion/demo/fm6a-wheel.sh` does exactly this (`hit`, `back`, `arcs` end with cancel; `release KEY`
really releases).

## Rules

- A release on `ask`, `shot` or `rec` sends a message to the user's main conversation. Replay one only when the
  user asked for that message; to look at the wheel, end with `cancel`.
- Never report a recommendation as something the user chose; it is only what one key showed.
- To turn the wheel off, push `fusion.wheel.layout` with empty rows and default `none` (Live Policy Bus). A broken
  key list in `fusion.wheel.params` also means no wheel, never a misplaced key.

## Not yet

- Forcing this screen onto the message (`ask`, `shot`): the gateway decides whether an invocation's screenshot
  rides with a message; the wheel cannot force it yet.
- `save` and `tr`: nothing hands the wheel this screen's picture or text yet, so there is nothing to save or
  translate. Both stop the recording, send nothing and say so.
- Recommendations for a real hold: the wheel is not told the page under a navigation-handle hold yet, so it asks
  for none and shows the default item. `fusion/act recommend` works with facts the caller gives.
