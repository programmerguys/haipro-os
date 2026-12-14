# livedata/* — topics for subscribed surfaces

Check [Home mode](home.md) and the authoritative source. An isolated [region](regions.md)
subscribes through [inputs.topics](region-inputs.md) and sees only the chosen topics in
`input.facts.topics`. Updating a subscribed topic can refresh visible code without compilation.
A bus write cannot install code or create a Home item. Home reads Feed from the original repository.
Broker reads list broker entries. The app merges them with local values, including region actions
on `region.<target>`. Do not overwrite those local publications.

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

`entry` is `{value, at, ttlMs, source}`. `delivered: false` means delivery is pending. Check
`livedata/status` and its error. A positive delivery receipt confirms the bus file, not a rendered view.

## Topic names and limits

`[a-z][a-z0-9_.-]{0,63}`, dotted by area: `trip.flight`, `trip.hotel`, `focus.session`, `meeting.next`,
`agenda.today`, `weather.now`, `countdown.target`. At most 64 topics, each value at most 8 KB of JSON. Keep values
small and flat; a surface should not need a schema migration.

Reserved topics the system itself reads or writes:

| Topic | Who | Shape |
| --- | --- | --- |
| `feed.cards` | written by Home (FeedBusMirror.kt) from the feed provider (Taku Memory reminders, dining, `feed/publish`) | `{pins: [card], cards: [card]}`, card `{id, app, summary, label, detail, value, createdAt, publisherKey?, motionKey?, quantityId?}`, at most 12 |

For the classic React Feed use `readFeed` in `src/minusone/feedModel.ts`. Keep its `objectId` as the
view key across layout or code changes. Provider calls use `id`. Set `pin.quantityId` on the
original card only for measurements, never IDs or dates. Compare trends only for the same
field and unit. These display hints cannot authorize an action.

## Reading a topic in a surface

```tsx
import {useLiveData, liveData} from '../liveshell/useLiveData';
const flight = useLiveData('trip.flight', {code: '', gate: '—', boardsAt: 0});
liveData.set('focus.session', {startedAt: Date.now(), minutes: 25}, {ttlMs: 25 * 60_000});   // an in-app write
```

Only components that read a topic re-render when it moves. An in-app write and a broker write for the same topic:
the later one wins.

## Error codes

`BAD_TOPIC`, `BAD_VALUE` (`json: true` and not JSON), `VALUE_TOO_LARGE`, `TOO_MANY_TOPICS`,
`LIVE_FAMILY_UNAVAILABLE` (the broker on this phone predates the bus: say so and stop).
