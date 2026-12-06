# HaiPro OS Phase 3: personal assets and the morning brief

HaiPro OS is a fork of Taku OS. Phase 3 adds the owner's long-lived personal data and a morning brief that ties it to the Phase 2 work-item board. Every piece follows the Phase 2 rules: new HaiPro files in the broker, commit to a copy and persist before publishing, owner-only state files, explicit error codes, and one access path shared by the Agent, ADB and the GUI.

Apps and tools have one form on HaiPro OS: a native Android APK. The Agent builds the ones the owner asks for on the phone with the `taku-app-development` skill, and the [HaiPro Suite](../flavors/haipro/apps/README.md) ships the four built-in ones. Phase 3 first also had sandboxed single-file HTML "mini apps" (`miniapps/*`, a sidebar panel and a WebView host); they overlapped with native APKs and were removed. A phone that ran them may still hold `<runtime>/haipro/miniapps/`; nothing reads it any more, and it can be deleted by hand.

| Piece | Source | State |
| --- | --- | --- |
| Personal asset library (facts, cards, places, owner profile) | [`PersonalAssetStore`](../system/assistant/broker/org/agentos/lab/PersonalAssetStore.java) | `<runtime>/haipro/assets.json` |
| Soul (the owner's persona for the assistant) | [`PersonalAssetStore.SoulFile`](../system/assistant/broker/org/agentos/lab/PersonalAssetStore.java) | `<runtime>/haipro/soul.md` |
| Layered personal context for every turn | [`PersonalContextInjector`](../system/assistant/broker/org/agentos/lab/PersonalContextInjector.java), wired in [`HarnessContext`](../system/assistant/broker/org/agentos/lab/HarnessContext.java) | — |
| RPC router and `brief/context` | [`HaiproControl`](../system/assistant/broker/org/agentos/lab/HaiproControl.java) | — |
| Morning brief definition | [`flavors/haipro/brief/`](../flavors/haipro/brief/README.md) | a cron binding on the event bus |

`<runtime>` is `/data/local/agentos/runtime`. Files are written atomically with mode `0600` in `0700` directories; an unreadable file is kept as `*.invalid-<ms>.json` and that part starts empty.

## Access

All calls use the Phase 2 native op `haipro` (UID 0, 1000 or 2000 only). The open-access provider maps `assets/*` and `brief/*` to it behind the `taku.root` scope, so an ordinary third-party app gets `PERMISSION_DENIED` unless the owner granted root scope in the App Permission Center. The refusal also carries `scope` (the scope the method needs) and `reason`: `BLOCKED` (the center is in Block mode, the default, where a per-app `taku.root` grant does not count until the owner switches to manual approval), `NOT_GRANTED`, `DENIED_BY_OWNER` or `UNVERIFIED` (the caller's identity or the permission store could not be checked). It describes only the caller's own standing.

```bash
URI=content://org.agentos.assistant.open-access
call() { adb shell content call --uri $URI --method "$1" --arg "'$2'"; }
```

## Personal assets

### Facts

A fact is a value that is true now and may change later, keyed by `domain` (`[a-z][a-z0-9_-]{0,31}`) and `key` (`[a-z0-9][a-z0-9_.-]{0,63}`). The record is `{id: "domain/key", domain, key, value, source, since, validUntil, retired, createdAt, updatedAt, history}`; `value` is text (≤ 2000), a number or a boolean.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `assets/facts/upsert` | `domain`, `key`, `value`, `source`?, `validUntil`? (epoch ms) | `fact` with `changed`. A different value (or reviving a retired fact) moves the old one into `history` as `{value, source, from, to}` (newest last, at most 20); the same value only refreshes the `source`/`validUntil` given (a new value without them clears them). 2 and 2.0 are the same number; `"2"` is not. `ASSET_FACT_CAPACITY` (2000) |
| `assets/facts/list` | `domain`?, `key`?, `includeHistory`?, `includeRetired`? | `facts` (sorted by domain, key; each with `active`), `count`. Retired facts and facts past `validUntil` are left out unless `includeRetired` |
| `assets/facts/retire` | `domain`, `key`, `reason`? | `fact` (`alreadyRetired` when repeated); `ASSET_FACT_NOT_FOUND` |

### Cards

`{id, name, relation, tags, channels: [{type, value, label}], notes, interactions: [{at, summary, channel}], lastInteractionAt, createdAt, updatedAt}`.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `assets/cards/upsert` | create: `name`, optional `id` (else `card_<n>`), `organization` (≤ 200), `role` (≤ 120), `relation`, `tags` (≤ 20, lower-cased, deduplicated), `channels` (≤ 10), `notes` (≤ 4000, multi-line), `interactions` (initial list). Update: `id` plus any of those fields, `interaction` (append one), `expectedUpdatedAt` | `card` with `created`. The log keeps the 100 most recent entries in time order. `ASSET_CARD_STALE`, `ASSET_CARD_USE_INTERACTION` (a list on update), `ASSET_CARD_NOT_FOUND` (`expectedUpdatedAt` on a new id), `ASSET_CARD_CAPACITY` (2000) |
| `assets/cards/get` | `id` | `card` with the full log. Cards stored before `organization`/`role` existed read them as `""` (also in lists and search) |
| `assets/cards/list` | `tag`?, `relation`? (case-insensitive), `limit`? (1–500, default 50) | `cards` sorted by name, `total`, `truncated`; each card without the log but with `lastInteraction` |
| `assets/cards/search` | `query`, `limit`? | Every whitespace-separated term must occur somewhere. Score: 100 per term in the name, 10 in relation, organization, role or tags, 1 in notes, channels or interactions; highest first |
| `assets/cards/delete` | `id` | `deleted` |

### Places

`{id, name, lat, lng, radiusMeters, tags, createdAt, updatedAt}`. Use the same `id` as the `placeId` of the owner's `location_arrival` watch, so an arrival event resolves to a named place.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `assets/places/upsert` | `id`, `name` and `lat`/`lng` on create; `radiusMeters`? (10–50000, default 150), `tags`? | `place` with `created`; `ASSET_PLACE_COORDINATES_REQUIRED`, `ASSET_PLACE_LAT_INVALID`, `ASSET_PLACE_LNG_INVALID`, `ASSET_PLACE_RADIUS_INVALID`, `ASSET_PLACE_CAPACITY` (200) |
| `assets/places/list` | `tag`?, `placeId`?, or `lat`+`lng` | `places`, `count`. With a coordinate: only the places whose circle contains it, nearest first, each with `distanceMeters` (haversine) |
| `assets/places/delete` | `id` | `deleted` |

### Owner profile (self)

The owner's own profile, imported for example from a Self-OS export: `profile` `{displayName, handle, headline, coreSummary, redlines}`, `pillars` `[{id, title, subtitle}]` and `nodes` `[{id, pillar, title, summary, body, tags, temporalState, validFrom, validUntil}]`.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `assets/profile/set` | any of `profile` (`displayName` required, `headline` ≤ 300, `coreSummary` ≤ 2000, `redlines` ≤ 20 × 300), `pillars` (≤ 20, unique `id`), `nodes` (≤ 200, unique `id`, `summary` ≤ 1000, `body` ≤ 4000) | `pillars`, `nodes`, `hasProfile`, `updatedAt`. Replaces only the sections given. `ASSET_PROFILE_EMPTY`, `ASSET_PROFILE_NAME_REQUIRED`, `ASSET_PROFILE_INVALID`, `ASSET_PILLARS_INVALID`, `ASSET_NODES_INVALID`, `ASSET_NODE_PILLAR_UNKNOWN` |
| `assets/profile/get` | `includeBodies`? (default true) | `profile` (or `null`), `pillars`, `nodes`, `updatedAt` |
| `assets/profile/node` | `id`; any of `pillar`, `title` (required for a new node), `summary`, `body`, `tags`, `temporalState`, `validFrom`, `validUntil`; `expectedUpdatedAt`? (the profile's `updatedAt` as read) | `node`, `created`, `updatedAt`. Creates or merges one node without resending the others. `ASSET_PROFILE_STALE` (the profile changed since that read), `ASSET_NODES_INVALID`, `ASSET_NODE_PILLAR_UNKNOWN`, `ASSET_TEXT_TOO_LONG` |

### Soul

`soul.md` is a Markdown persona the owner writes for the assistant: its name, voice, default language and red lines. It lives beside `assets.json`, owner-only (`0600`), and can also be edited by hand; a missing file is an empty soul.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `assets/soul/get` | — | `soul` (text, `""` when none), `present`, `length` |
| `assets/soul/set` | `text` (≤ 8000; `""` removes the file) | `present`, `length`; `ASSET_SOUL_TEXT_REQUIRED`, `ASSET_TEXT_TOO_LONG` |

### Personal context in every turn

When there is a soul or any personal data, every Agent turn (Gemini through agy and Codex alike, new and existing conversations) receives a `personalContext` field in its context update: `{note, text}`. `text` is at most 3600 characters in four layers, each with its own share and a marked cut: **Soul** (the persona; it replaces the default assistant name, voice and reply language, while safety, confirmation and tool rules stay), **Owner** (name, headline, summary, red lines, one line per pillar), **Facts** (the facts in force as `domain/key: value`, current values only) and **People** (name and relation of each card; details through `assets/cards/search`). The block is a pure function of the stored data, so it is sent again only when something changed, and in full whenever a new agent session starts. With no soul and no data there is no field, and turns are exactly as without HaiPro.

Shared errors: `ASSET_TAGS_INVALID`, `ASSET_TEXT_TOO_LONG`, `ASSET_LIMIT_INVALID`, `ASSET_QUERY_REQUIRED`, `ASSET_FIELD_INVALID`, `UNSUPPORTED_PARAMETER`, `STATE_STORE_FULL` (the document's 4 MiB cap), `HAIPRO_UNAVAILABLE`.

## Morning brief

`brief/context` `{domains?, maxItems? (1–50, default 10), contactDays? (1–365, default 30)}` returns `{schema: "haipro.brief-context/1", generatedAt, date, zone, workItems, workItemCounts, facts, dueContacts, assetCounts}`: open work items in board order, facts in force (optionally only some domains), and up to five `keep-in-touch` cards without an interaction for `contactDays`, oldest first. Errors: `BRIEF_DOMAINS_INVALID`, `BRIEF_FIELD_INVALID`, `UNSUPPORTED_PARAMETER`.

The brief is a cron binding on the event bus that starts a read-only Agent turn. [`flavors/haipro/brief/daily-brief.json`](../flavors/haipro/brief/daily-brief.json) defines the schedule, delivery, sources and sections; [`brief.py`](../flavors/haipro/brief/brief.py) validates it and renders the one `events/set` call (`cron`, `label`, fixed `instructions`, `authorization: "proposal"`, `permissionMode: "readOnly"`). The turn reads `brief/context`, Memory `agenda` and `nudges`, and today's calendar, and writes at most the configured number of items with their source ids.

```bash
call assets/facts/upsert '{"domain":"car","key":"plate","value":"A-12345","source":"owner"}'
call assets/places/upsert '{"id":"office","name":"Office","lat":31.2304,"lng":121.4737,"radiusMeters":200}'
call assets/cards/upsert '{"name":"Lin","relation":"mentor","tags":["keep-in-touch"]}'
call brief/context '{}'
python3 flavors/haipro/brief/brief.py --thread <conversation> --command
```

## Tests

```bash
bash system/assistant/test-haipro-host.sh            # HaiproAssetsTest (+ Phase 2 tests)
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

## Upstream touch points

New files hold all Phase 3 logic. Small edits in upstream files, the likely merge points when syncing Taku OS:

- `HaiproControl.java` (HaiPro-owned): new actions and wiring.
- `AgentOpenAccessPolicy.java` / `AgentOpenAccessProvider.java`: the `assets/` and `brief/` prefixes.
- Host test scripts that compile `HaiproControl.java` list the new broker files.
