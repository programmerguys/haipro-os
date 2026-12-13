# livemorph/* — Proactive scenes: one call puts a scene on the bus and on the camera-cutout island

For an authorized change that needs a new visible surface, apply [Taku design defaults](design.md)
and [review the actual UI](design-review.md). A scene trigger alone does not authorize new code.

A scene the owner is in (a flight to catch, a focus session, the morning, the evening) becomes, in one call:

1. **Live data** every live surface reads: `morph.scene` (`{scene, title, hash, at, until, origin}`) and
   `morph.context` (the context object you pass), written through `livedata/*` in about a second, nothing compiled.
2. **SystemUI's own camera-cutout island** (`island: true`, the default): the broker asks TakuAgent to post the scene
   as a `taku.island.v2` activity (flight: countdown to boarding and the gate; focus: countdown to the end; other
   scenes: the title). SystemUI is the only island presenter; never draw an island in a live surface.
3. **A signal to you** (`wakeAgent: true`): a `livemorph` perception event in the ambient hub. The owner's ambient
   rules, quiet hours, cooldown and hourly budget decide whether it starts a turn; a woken turn is read-only, so offer
   the board and build it when the owner agrees.

The same scene with the same title, context and data inside the cooldown (5 minutes) is `throttled`: nothing is written or
signalled again. A trigger with changed context goes through at once; `force: true` skips the cooldown.

Each action is a `content call` on `content://org.agentos.assistant.open-access` (see "How to call" in
[../SKILL.md](../SKILL.md)).

## Actions

| Action | Body | Answer (`result`) |
| --- | --- | --- |
| `livemorph/trigger` | `scene` (`flight` \| `focus` \| `morning` \| `evening` \| `custom`), `title?` (≤ 80), `context?` (object or JSON string, ≤ 4 KB), `data?` (≤16 topic/value pairs, non-null), `island?` (true), `wakeAgent?` (false), `ttlMs?` (12 h; 1 min … 7 d), `origin?` (`agent` \| `user` \| `schedule` \| `event` \| `livelab`), `force?` | `{triggered, throttled, scene, hash, active, sceneId, generation, seq, delivered, deliveryPending, topics, island:{requested, sent, error?}, wake:{requested, sent, decision?, error?}}`; throttled: `{throttled:true, retryInMs, active}` |
| `livemorph/status` | `limit?` (10, ≤ 30) | `{active, schedule, recent:[{at, scene, title, hash, origin, outcome: triggered\|throttled\|cleared, island, wake}], cooldownMs, scenes, zone}` (newest first) |
| `livemorph/schedule` | `morning?:{enabled?, at?: "HH:MM", title?}`, `evening?:{…}`, `events?:{enabled?}`, `enabled?: false` (all off) | `{schedule, zone}` |
| `livemorph/clear` | `sceneId` and `generation` from trigger or status. Optional `topics` (≤16 names) for cleanup diagnostics | `{cleared, topics, skippedTopics, failedTopics, island:{sent}, deliveryPending}` |

A scene and its owned `data` keys share a single durable write, TTL and sequence. Retriggering replaces the
previous scene and removes its owned keys. An independent `livedata/set` releases ownership of the key.
Pass both `sceneId` and `generation` to clear. An old clear returns `LIVE_MORPH_STALE`. A legacy clear without
these arguments ends whichever scene is active now. Never use that form for deferred cleanup. Other writers'
keys are preserved even if listed in `topics`. Clearing ends the data and island, not the page source.

`deliveryPending` means the broker saved the change but still needs to deliver the snapshot. Check
`livemorph/status` for `active` and `island` (`sent` = broadcast accepted, `received` = receiver replied,
`result` = posted, cleared or a local error). `presented: null` means actual presentation is unverified.
`historySaved: false` reports a failure of the separate recent/cooldown journal. Live Lab can show a temporary
local preview when the caller is refused. A preview never writes the broker or replaces a broker scene.

Context the island reads (everything else is yours for the subpage): `flight`: `code`, `from`, `to`, `gate`, `seat`,
`boardsAt` (epoch ms); `focus`: `minutes`, `endsAt` (epoch ms), `task`; `morning` / `evening` / `custom`: `line`.

The schedule is **off by default**. Turn a rule on only when the owner asks ("每天早上 7 点半给我早安简报"). A morning
or evening rule fires once a day within two hours after its time, with `island: true, wakeAgent: true,
origin: "schedule"`. `events` gates triggers from other automations (`origin: "event"`), refused while it is off.

## The standard loop (Proactive context, or the owner states a lasting scene)

```sh
D=content://org.agentos.assistant.open-access
hp() { if [ "$#" -ge 2 ]; then content call --uri "$D" --method "$1" --arg "$2"; else content call --uri "$D" --method "$1"; fi; }

# 1. A live subpage beside the desktop (new file + registry entry, never touch the owner's icon page).
#    liveui/write src/livehome/subpages/FlightBoard.tsx, liveui/write src/livehome/subpages/registry.ts
#    (see liveui.md, "Live subpages").
hp liveui/apply '{"summary":"出行：NH968 航班副屏"}'
hp liveui/tag '{"name":"出行·东京 12-14"}'
# 2. One transaction for the scene and its data, then request the island.
hp livemorph/trigger '{"scene":"flight","title":"东京 NH968 出发","context":{"code":"NH968","gate":"112","boardsAt":1796850000000},"data":{"trip.flight":{"code":"NH968","gate":"112","boardsAt":1796850000000}},"ttlMs":7200000}'
# For a gate change trigger again with updated context and data. Keep the new sceneId and generation.

# When the scene ends ("落地了", "专注结束", "结束了"):
#    remove the registry entry and delete the board file, then apply (or liveui/undo if it was the last change)
hp liveui/write '{"path":"src/livehome/subpages/FlightBoard.tsx","delete":true}'
hp liveui/apply '{"summary":"出行结束：移除航班副屏"}'
# Use the actual pair returned for the scene you own. These are placeholders.
hp livemorph/clear '{"sceneId":"example-9","generation":9}'
```

Tell the owner in one line what changed and how to go back ("主桌面右滑是航班看板，挖孔岛在倒计时；说「结束」就收起").

## Errors

| `code` | Meaning |
| --- | --- |
| `LIVE_MORPH_BAD_SCENE` | `scene` is not one of the five |
| `LIVE_MORPH_BAD_CONTEXT` / `LIVE_MORPH_CONTEXT_TOO_LARGE` | `context` is not a JSON object / over 4 KB of JSON |
| `LIVE_MORPH_BAD_ORIGIN` | unknown `origin` |
| `LIVE_MORPH_EVENTS_OFF` | an `origin: "event"` trigger while the events switch is off |
| `LIVE_MORPH_DATA_FAILED` | the live data bus refused (`livedata` holds its answer); nothing was signalled |
| `LIVE_MORPH_BAD_SCHEDULE` | `at` is not `HH:MM`, or `enabled: true` (rules are turned on one by one) |
| `LIVE_MORPH_BAD_TOPICS` | more than 16 extra topics, or a bad topic name |

A signal that does not go out never fails the call: the data is written, and `island.error` / `wake.error` say why.
