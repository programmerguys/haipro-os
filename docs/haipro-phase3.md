# HaiPro OS Phase 3: personal assets, mini apps and the morning brief

HaiPro OS is a fork of Taku OS. Phase 3 adds the owner's long-lived personal data, single-file tools the Agent can build for the owner, and a morning brief that ties both to the Phase 2 work-item board. Every piece follows the Phase 2 rules: new HaiPro files in the broker, commit to a copy and persist before publishing, owner-only state files, explicit error codes, and one access path shared by the Agent, ADB and the GUI.

| Piece | Source | State |
| --- | --- | --- |
| Personal asset library (facts, cards, places, owner profile) | [`PersonalAssetStore`](../system/assistant/broker/org/agentos/lab/PersonalAssetStore.java) | `<runtime>/haipro/assets.json` |
| Soul (the owner's persona for the assistant) | [`PersonalAssetStore.SoulFile`](../system/assistant/broker/org/agentos/lab/PersonalAssetStore.java) | `<runtime>/haipro/soul.md` |
| Layered personal context for every turn | [`PersonalContextInjector`](../system/assistant/broker/org/agentos/lab/PersonalContextInjector.java), wired in [`HarnessContext`](../system/assistant/broker/org/agentos/lab/HarnessContext.java) | — |
| Mini-app library and per-app storage | [`MiniAppStore`](../system/assistant/broker/org/agentos/lab/MiniAppStore.java) | `<runtime>/haipro/miniapps/ma-<slug>.json`, `ms-<slug>.json` |
| RPC router and `brief/context` | [`HaiproControl`](../system/assistant/broker/org/agentos/lab/HaiproControl.java) | — |
| Mini Apps panel | [`MiniAppsScreen`](../system/agent-app/src/panels/MiniAppsScreen.tsx), [`miniApps.ts`](../system/agent-app/src/panels/miniApps.ts) | — |
| Mini-app sandbox | [`MiniAppActivity`](../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/MiniAppActivity.kt), [`MiniAppBridge`](../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/MiniAppBridge.kt) | — |
| Bundled example | [`flavors/haipro/miniapps/focus-timer.html`](../flavors/haipro/miniapps/focus-timer.html) | — |
| Morning brief definition | [`flavors/haipro/brief/`](../flavors/haipro/brief/README.md) | a cron binding on the event bus |

`<runtime>` is `/data/local/agentos/runtime`. Files are written atomically with mode `0600` in `0700` directories; an unreadable file is kept as `*.invalid-<ms>.json` and that part starts empty.

## Access

All calls use the Phase 2 native op `haipro` (UID 0, 1000 or 2000 only). The open-access provider maps `assets/*`, `miniapps/*` and `brief/*` to it behind the `taku.root` scope, so an ordinary third-party app gets `PERMISSION_DENIED` unless the owner granted root scope in the App Permission Center. Taku Agent reaches only the mini-app reads and storage, through the signed gateway action `miniapps` (see below).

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
| `assets/cards/upsert` | create: `name`, optional `id` (else `card_<n>`), `relation`, `tags` (≤ 20, lower-cased, deduplicated), `channels` (≤ 10), `notes` (≤ 4000, multi-line), `interactions` (initial list). Update: `id` plus any of those fields, `interaction` (append one), `expectedUpdatedAt` | `card` with `created`. The log keeps the 100 most recent entries in time order. `ASSET_CARD_STALE`, `ASSET_CARD_USE_INTERACTION` (a list on update), `ASSET_CARD_NOT_FOUND` (`expectedUpdatedAt` on a new id), `ASSET_CARD_CAPACITY` (2000) |
| `assets/cards/get` | `id` | `card` with the full log |
| `assets/cards/list` | `tag`?, `relation`? (case-insensitive), `limit`? (1–500, default 50) | `cards` sorted by name, `total`, `truncated`; each card without the log but with `lastInteraction` |
| `assets/cards/search` | `query`, `limit`? | Every whitespace-separated term must occur somewhere. Score: 100 per term in the name, 10 in relation or tags, 1 in notes, channels or interactions; highest first |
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

### Soul

`soul.md` is a Markdown persona the owner writes for the assistant: its name, voice, default language and red lines. It lives beside `assets.json`, owner-only (`0600`), and can also be edited by hand; a missing file is an empty soul.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `assets/soul/get` | — | `soul` (text, `""` when none), `present`, `length` |
| `assets/soul/set` | `text` (≤ 8000; `""` removes the file) | `present`, `length`; `ASSET_SOUL_TEXT_REQUIRED`, `ASSET_TEXT_TOO_LONG` |

### Personal context in every turn

When there is a soul or any personal data, every Agent turn (Gemini through agy and Codex alike, new and existing conversations) receives a `personalContext` field in its context update: `{note, text}`. `text` is at most 3600 characters in four layers, each with its own share and a marked cut: **Soul** (the persona; it replaces the default assistant name, voice and reply language, while safety, confirmation and tool rules stay), **Owner** (name, headline, summary, red lines, one line per pillar), **Facts** (the facts in force as `domain/key: value`, current values only) and **People** (name and relation of each card; details through `assets/cards/search`). The block is a pure function of the stored data, so it is sent again only when something changed, and in full whenever a new agent session starts. With no soul and no data there is no field, and turns are exactly as without HaiPro.

Shared errors: `ASSET_TAGS_INVALID`, `ASSET_TEXT_TOO_LONG`, `ASSET_LIMIT_INVALID`, `ASSET_QUERY_REQUIRED`, `ASSET_FIELD_INVALID`, `UNSUPPORTED_PARAMETER`, `STATE_STORE_FULL` (the document's 4 MiB cap), `HAIPRO_UNAVAILABLE`.

## Mini apps

A mini app is one HTML file (≤ 256 KiB UTF-8) with inline CSS and JavaScript. The Agent publishes it; the owner opens it from Taku Agent's sidebar (**Mini Apps**, `taku-agent://mini-apps`).

### Library

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `miniapps/upload` | `chunk` (≤ 32,000 characters), `uploadId`? | `uploadId`, `bytes`, `chunks`, `expiresAt`. A request on the open-access provider is capped at 48,000 characters, so pages larger than that arrive in chunks. Uploads are in memory only, at most 4, dropped 10 minutes after their last chunk or when they pass 256 KiB. `MINIAPP_UPLOAD_CHUNK_INVALID`, `MINIAPP_UPLOAD_CHUNK_TOO_LARGE`, `MINIAPP_UPLOAD_NOT_FOUND`, `MINIAPP_UPLOAD_CAPACITY` |
| `miniapps/publish` | `slug`, `html` or `uploadId`, `title` (required on create, ≤ 80), `subtitle`?, `note`?, `expectedVersion`? (0 = must not exist yet) | `app` with the new `version`, `sha256`, `bytes` and the kept `versions` (last 5). Restores an archived app. `MINIAPP_STALE`, `MINIAPP_CAPACITY` (64) |
| `miniapps/list` | `includeArchived`? | `apps` (metadata only, newest first), `count` |
| `miniapps/read` | `slug`, `version`? | `app`, `version`, `html`; `MINIAPP_VERSION_NOT_FOUND` once a version dropped out of the last 5 |
| `miniapps/rollback` | `slug`, `toVersion`, `note`? | republishes that version's HTML as the next version (`rolledBackFrom`); `MINIAPP_ALREADY_CURRENT` |
| `miniapps/archive` | `slug`, `archived`? (default `true`) | hides or restores the app; code and storage are kept (`unchanged` when already in that state) |

`slug` is `[a-z][a-z0-9-]{1,27}` without a trailing or doubled hyphen. Static HTML checks: `MINIAPP_HTML_REQUIRED`, `MINIAPP_HTML_TOO_LARGE`, `MINIAPP_HTML_CONTROL_CHARACTER`, and case-insensitive refusals of `<iframe`/`<frame` (`MINIAPP_HTML_FORBIDDEN_FRAME`), `<object`/`<embed` (`MINIAPP_HTML_FORBIDDEN_EMBED`), `<base` (`MINIAPP_HTML_FORBIDDEN_BASE`), `http-equiv` (`MINIAPP_HTML_FORBIDDEN_META`) and `http://` anywhere (`MINIAPP_HTML_INSECURE_URL`). They are a first line of defense; the sandbox below is the boundary.

### Storage

Each app has its own key-value store, kept in a separate file so a publish never rewrites user data and a large write never rewrites the HTML history. Values are strings (the page's `haipro.storage` stores JSON).

| Call | Arguments | Result |
| --- | --- | --- |
| `miniapps/storage/get` | `slug`, `key` | `key`, `found`, `value` (or `null`), `updatedAt` |
| `miniapps/storage/set` | `slug`, `key`, `value` | `key`, `updatedAt`, `usedBytes`, `keys` |
| `miniapps/storage/delete` | `slug`, `key` | `key`, `deleted` |
| `miniapps/storage/list` | `slug`, `prefix`? | `keys` (`key`, `bytes`, `updatedAt`, no values), `count`, `usedBytes`, `limits` |

Limits: key `[A-Za-z0-9_.:-]{1,128}`, value ≤ 128 KiB, ≤ 256 keys and ≤ 1 MiB (keys plus values) per app. Errors: `MINIAPP_STORAGE_KEY_INVALID`, `MINIAPP_STORAGE_VALUE_INVALID`, `MINIAPP_STORAGE_VALUE_TOO_LARGE`, `MINIAPP_STORAGE_KEYS_FULL`, `MINIAPP_STORAGE_FULL`, `MINIAPP_NOT_FOUND`, `MINIAPP_ARCHIVED` (writes to an archived app; reads still work).

### Panel, gateway and sandbox

- **Gateway.** Taku Agent calls `miniapps {operation, args}` on the signed Agent gateway. `operation` is one of `list`, `read`, `storage/get`, `storage/set`, `storage/delete`, `storage/list` (`UNSUPPORTED_MINIAPP_OPERATION` otherwise); `args` may not contain `op` or `action`. The gateway forwards it as `miniapps/<operation>` on the `haipro` op, so the panel and the Agent see the same data and errors. Like `events`, it needs unlocked Android user 0. Its request limit is 300,000 characters, enough for a 128 KiB value after JSON escaping.
- **Panel.** `MiniAppsScreen` lists live apps newest first. Opening one reads its current HTML, inserts the bridge shim (`wrapMiniAppHtml`) right after `<head>`, and hands it to the native module `openMiniApp(slug, title, html)`. The HTML goes through an in-process session token, not an Intent, so it never meets the Binder transaction limit.
- **Sandbox.** `MiniAppActivity` (not exported) loads the page with an opaque origin and JavaScript on, and switches off everything else: network loads (blocked and intercepted with 403), cookies, DOM storage, file and content access, geolocation, permission requests, new windows and navigation. The page has no access to the app's account, sessions, threads or any credential.
- **Bridge.** The shim defines a frozen `window.haipro.storage` with `get`, `set`, `delete` and `list` (Promises; errors carry `code`; a reply that never arrives rejects with `BRIDGE_TIMEOUT` after 10 s) and removes the native handle from `window` before any page script runs. Each call is one `postMessage(string)` of `{id, method, key?, value?, prefix?}`. `MiniAppBridge.request` refuses any other field (`UNSUPPORTED_PARAMETER`), so a page can never name a slug or an action: every call becomes `miniapps storage/<method>` on the slug the activity opened.

## Morning brief

`brief/context` `{domains?, maxItems? (1–50, default 10), contactDays? (1–365, default 30)}` returns `{schema: "haipro.brief-context/1", generatedAt, date, zone, workItems, workItemCounts, facts, dueContacts, assetCounts}`: open work items in board order, facts in force (optionally only some domains), and up to five `keep-in-touch` cards without an interaction for `contactDays`, oldest first. Errors: `BRIEF_DOMAINS_INVALID`, `BRIEF_FIELD_INVALID`, `UNSUPPORTED_PARAMETER`.

The brief is a cron binding on the event bus that starts a read-only Agent turn. [`flavors/haipro/brief/daily-brief.json`](../flavors/haipro/brief/daily-brief.json) defines the schedule, delivery, sources and sections; [`brief.py`](../flavors/haipro/brief/brief.py) validates it and renders the one `events/set` call (`cron`, `label`, fixed `instructions`, `authorization: "proposal"`, `permissionMode: "readOnly"`). The turn reads `brief/context`, Memory `agenda` and `nudges`, and today's calendar, and writes at most the configured number of items with their source ids.

```bash
call assets/facts/upsert '{"domain":"car","key":"plate","value":"A-12345","source":"owner"}'
call assets/places/upsert '{"id":"office","name":"Office","lat":31.2304,"lng":121.4737,"radiusMeters":200}'
call assets/cards/upsert '{"name":"Lin","relation":"mentor","tags":["keep-in-touch"]}'
call miniapps/publish '{"slug":"hello","title":"Hello","html":"<!doctype html><h1>Hello</h1>"}'
call brief/context '{}'
python3 flavors/haipro/brief/brief.py --thread <conversation> --command
```

The focus-timer example is about 7 KB, below the 48,000-character request limit, so an Agent publishes it in one call (its HTML contains single quotes, so pass it from a script rather than a hand-quoted shell line); anything larger uses `miniapps/upload` first.

## Tests

```bash
bash system/assistant/test-haipro-host.sh            # HaiproAssetsTest, HaiproMiniAppsTest (+ Phase 2 tests)
bash system/assistant/test-agent-gateway-host.sh     # AgentGatewayProtocolTest: the `miniapps` gateway action
(cd system/agent-app && node --test src/panels/miniApps.test.mjs)
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

`MiniAppBridgeTest` (Kotlin, `modules/taku-agent/android/src/test`) covers the native validator. What still needs an isolated emulator with matching Assistant, task service and Taku Agent builds: opening a published app from the panel, `haipro.storage` round trips through the real gateway, and the sandbox's network block on a real WebView.

## Upstream touch points

New files hold all Phase 3 logic. Small edits in upstream files, the likely merge points when syncing Taku OS:

- `HaiproControl.java` (HaiPro-owned): new actions and wiring.
- `AgentOpenAccessPolicy.java` / `AgentOpenAccessProvider.java`: the `assets/`, `miniapps/`, `brief/` prefixes.
- `AgentGatewayProtocol.kt` / `AgentGatewayProvider.kt`: the `miniapps` action, its operation list and request limit; `agent-gateway.md`.
- `system/agent-app`: `native/agent.ts` (action type, `openMiniApp`), `native/assistantRoute.ts` (`mini-apps` deep link), `chat/ChatSidebar.tsx` (optional `openMiniApps` row), `chat/chatText.ts` (one label), `components/AgentChatScreen.tsx` (one sidebar action), `TakuAgentModule.kt` (`openMiniApp`) and the module manifest (`MiniAppActivity`).
- Host test scripts that compile `HaiproControl.java` list the two new broker files.
