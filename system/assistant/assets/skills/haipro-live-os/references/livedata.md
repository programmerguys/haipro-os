# livedata/* — the live data bus: the numbers every live surface shows

A live surface (the desktop, the lock canvas, the island, the control center, a system tool) is written once with
`liveui/*`. What it shows that changes — a flight's gate, a countdown target, a focus session, the next meeting, the
weather, the island's line — lives on the bus, one **topic** per thing. `livedata/set` reaches every surface reading
that topic in about a second: no compile, no hot patch, no new version on the personal branch.

Each action is a `content call` on `content://org.agentos.assistant.open-access` (see "How to call" in
[../SKILL.md](../SKILL.md)).

## Copy-paste

```sh
D=content://org.agentos.assistant.open-access
hp() { if [ "$#" -ge 2 ]; then content call --uri "$D" --method "$1" --arg "$2"; else content call --uri "$D" --method "$1"; fi; }

hp livedata/set '{"topic":"trip.flight","value":{"code":"NH968","from":"PEK","to":"HND","gate":"112","boardsAt":1765690800000},"ttlMs":43200000}'
hp livedata/set '{"topic":"island","value":{"title":"NH968 · 登机口 112","value":"42m","tone":"live","progress":0.4,"rows":[{"label":"登机","value":"13:20"},{"label":"座位","value":"32A"}]}}'
hp livedata/get '{"topic":"trip.flight"}'
hp livedata/list
hp livedata/set '{"topic":"island","value":null}'       # null clears one topic
hp livedata/clear '{"topic":"trip.flight"}'             # same
hp livedata/clear                                       # every topic (the mode is over)
hp livedata/status                                      # {seq, topics, delivered, error}
```

## Actions

| Action | Body | Answer |
| --- | --- | --- |
| `livedata/set` | `topic`, `value` (any JSON; `null` clears), optional `ttlMs` (expires on its own; ≤ 7 days), optional `json: true` when `value` is a JSON *string* to parse | `{topic, entry, seq, delivered}` |
| `livedata/get` | `topic` | `{topic, entry}` (`entry` null when absent) |
| `livedata/list` | — | `{topics: {name: entry}, count}` |
| `livedata/clear` | optional `topic` (none: all) | `{seq, delivered}` |
| `livedata/status` | — | `{schema, seq, boot, topics, delivered, error}` |

`entry` is `{value, at, ttlMs, source}`, plus `sceneId, generation` on scene-owned values. `deliveryPending: true`
means the change is durable and delivery still needs retry. Check `livedata/status` to retry, even for an empty bus.
A new `livedata/set` on a scene-owned extra releases its ownership. Use `livemorph/trigger` for atomic updates.
The broker manages `morph.scene` together with `morph.context`. Single-key edits to this pair return `SCENE_TOPIC_MANAGED`.

## Topic names and limits

`[a-z][a-z0-9_.-]{0,63}`, dotted by area: `trip.flight`, `trip.hotel`, `focus.session`, `meeting.next`,
`agenda.today`, `weather.now`, `countdown.target`. At most 64 topics, each value at most 8 KB of JSON. Keep values
small and flat; a surface should not need a schema migration.

Reserved topics the system itself reads or writes:

| Topic | Who | Shape |
| --- | --- | --- |
| `feed.cards` | written by Home (FeedBusMirror.kt) from the feed provider (Taku Memory reminders, dining, `feed/publish`) | `{pins: [card], cards: [card]}`, card `{id, app, summary, label, detail, value, createdAt}`, at most 12 |

## Reading a topic in a surface

```tsx
import {useLiveData, liveData} from '../liveshell/useLiveData';
const flight = useLiveData('trip.flight', {code: '', gate: '—', boardsAt: 0});
liveData.set('focus.session', {startedAt: Date.now(), minutes: 25}, {ttlMs: 25 * 60_000});   // an in-app write
```

Only components that read a topic re-render when it moves. An in-app write and a broker write for the same topic:
the later one wins for ordinary names. The merged view reserves capacity for all broker keys and fills
remaining slots deterministically with unexpired local entries. The app cannot shadow managed scene values.

## Error codes

`LIVE_DATA_STORE_FAILED` (no write), `DOCUMENT_TOO_LARGE` (bus >1 MiB), `BAD_TOPIC`, `BAD_VALUE` (`json: true` and not JSON), `VALUE_TOO_LARGE`, `TOO_MANY_TOPICS`,
`LIVE_FAMILY_UNAVAILABLE` (the broker on this phone predates the bus: say so and stop).
