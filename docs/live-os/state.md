# State cells (PR B1)

State that must outlive the code holding it: when TakuAgent's JS is hot-cut, rolled back, swapped with its APK or
killed, the new generation reads back what the old one left: the open conversation, the screen stack, open panels,
the composer's caret, the reply cursor and Home's page. Contract: spec §3.1–§3.4 and §3.7
(`.tmp-verify/fable52-999-live-os-engineering-spec.md`); machine-readable table: [`spec/live-state/cells.json`](../../spec/live-state/cells.json).

## Layers

| Layer | Where | What |
| --- | --- | --- |
| Kernel (pure Java, no Android) | `system/live-kernel/java/com/haipro/live/state/` | `StateLog` (HCS1 mmap log), `Envelope`, `Codec`, `CellSpec`, `StateCells`, `AgentCells` (the table above as code), `StateJson` |
| TakuAgent native | `modules/taku-agent/.../bridge/liveos/state/` | `StateInstaller` (registers `state.put\|get\|remove\|keys\|dump` on `LiveOsHost`), `AgentStateStore` (the one store, `files/live_state/agent.kv`), `StateCalls`, `TrialWatch` |
| Home | `modules/taku-home/.../ui/HomePageMemory.kt` | the `home/pager` cell |
| JS client | `src/native/stateCells.ts` | read / write / clear / keys / dump over `liveOsCall`, migrations, TTL |
| JS contract | `src/state/restoreContract.ts`, `src/state/agentState.ts`, `src/state/useChatStateCells.ts`, `src/chat/chatHotCutKeeper.ts` (`createChatPlaceKeeper`) | cell codecs, restore order, throttled writers, the React write and restore points |
| Host | `flavors/haipro/liveos/cli/state.py`, `flavors/haipro/liveos/demo/state-chaos.sh` | `haipro live state dump\|diff`; the §3.7 chaos run |

## Format

The file is HCS1, byte for byte the format of `HotCutStateSnapshot.kt` (a golden file both implementations must
write identically: `spec/live-state/fixtures/hcs1/interop.kv`):

```
"HCS1" · u32 used · records { u32 crc · u16 keyLen · i32 valueLen (-1 = deleted) · key · value }   little-endian
```

Every value StateCells writes is wrapped:

```
0xC1 · u16 major version · u32 writer epoch · u48 written-at ms · payload (UTF-8 JSON)
```

A value without `0xC1` is an older writer's bare value: version 0. Drafts and scroll anchors stay bare in
`hot_cut/state.kv` (they are version 0 rows of the table).

## Evolution rules (spec §3.3) and where they are enforced

| Rule | Enforced by |
| --- | --- |
| Only add optional fields within a major version; readers ignore unknown fields | the codecs (`decode` keeps known fields only; goldens include an unknown field) |
| Expand, then contract: while the writing generation is in its trial, write the previous major version | `StateCells.putRaw` / `Cell.set` with `TrialProbe`; `CellSpec` refuses a v≥2 type without a downgrade; JS sends `prev` and native picks |
| Never touch what you cannot read: park it under `quarantine/<key>@<v>` | `StateCells.park`; claimed back by a reader that knows the version; at most 64 parked, then a write over a newer value is refused (`STATE_QUARANTINE_FULL`) instead of deleting it |
| Migrations are pure and lazy, with goldens per version | `Codec.upgrade` (Java), `upgrade` (JS); never written back; `spec/live-state/fixtures/<type>/v<N>.json` |
| Input typed during the trial survives the rollback | the trial downgrade above, tested as a rollback scenario in both suites |

A downgrade must be lossless: it keeps newer fields as extras that the older reader ignores, and the migration up
prefers them. The test-only `_test.counter` goldens exercise this over three versions (the first version of the
fixtures lost a field on `v2 → v1 → v2`, which is exactly what the round-trip test is for).

Trial detection (`TrialWatch`): the hot-bundle slot state (`state.status == "TRIAL"`), read in the background. A
reading older than 250 ms answers "in trial": a trial-time write is readable by both generations, so that error
costs nothing.

Lifetimes use the wall clock. A value past its TTL, or written more than a TTL in the future (the clock was set
back), reads as expired. The sweep at store open deletes only values whose age is positive and past the TTL; values
without a TTL and parked values are never swept.

## Restore order

`session/current` → `nav/route` → `panel/*` → composer (attachment refs; drafts and scroll are restored by the
existing hot-cut keeper when the composer mounts) → composer focus → stream cursor. `runRestore` reads them all once
on first use, before any write; a failed, expired or unknown-version cell is skipped and recorded in the
`liveos/restore` report (also the timing source for the chaos run), and never blocks the next one.

| Cell | Restore point |
| --- | --- |
| `session/current` | `useAgentController` startup: preferred over the stored main thread, after an explicit route |
| `nav/route` | `useRouteMemory` in the root layout: pushes the screens above the index, only onto a fresh start at `/` |
| `panel/<host>` | `AgentChatScreen` initial state: sidebar, All Tasks sheet, Bot settings sheet |
| `composer/<s>/attachments` | a check only: the native draft owns the attachment files and already survives reloads and kills |
| `composer/<s>/focus` | `useComposerFocusMemory`: once the draft is ready, focus and selection on the next frame |
| `stream/<s>` | first ready batch of a subscription: a snapshot behind it in the same broker epoch runs the recovery read |
| `home/pager` | `RememberHomePage`, first composition, once per process, only onto the page the pager started on |

## Decisions to review

- **Cold start behaviour changes.** `session/current` has no TTL and `nav/route` lives 24 h (spec §3.4 table), and
  the store cannot tell a `kill -9` from the owner swiping the app away. So a normal cold start now reopens the last
  conversation (not TAKU) and the screens that were open within a day. Shorten the TTLs in `cells.json` (and the
  three mirrors, which the tests keep in step) if that is not wanted.
- **`stream/<s>` is a watermark, not a resubscription cursor.** The reducer state of a session stream is not
  persisted (transcripts do not belong in 16 KB cells), so a fresh runtime must subscribe from a snapshot; resuming
  from the stored sequence would drop the history. The cell detects a broker that regressed instead.
- **`assistant/session`** is specified (table, codec, goldens) but not wired: `AssistantSession` is outside B1's
  file ownership.
- **Keyboard.** The contract promises focus intent (input focused again, selection kept); whether the keyboard can
  stay up across a JS reload is the device question of §3.4, answered in the device round.

## Costs measured

Host JVM, logic evidence only (device numbers come from the Pixel 9 round): `putRaw` p50 0.2 µs, p99 ≈ 2–7 µs;
a compaction of the 64 KB log costs up to ≈ 6.5 ms and happens about every 440 writes of 150 bytes. Focus is
written at most every 100 ms and the stream cursor every 500 ms, so a compaction falls on the JS thread at most
every ~44 s of continuous typing.

## Commands

```
bash system/live-kernel/test-state.sh                       # kernel: 180+ checks, the golden, the microbenchmark
(cd system/agent-app && node --test src/native/stateCells.test.mjs src/chat/chatHotCutKeeper.test.mjs)
(cd system/agent-app/android && ./gradlew --max-workers=4 :taku-agent-bridge:testDebugUnitTest)   # StateInstallerTest, StateLogInteropTest
python3 -B -m unittest flavors/haipro/tests/test_liveos_state_cli.py
haipro live state dump [--serial S] --out before.json; haipro live state diff before.json after.json
flavors/haipro/liveos/demo/state-chaos.sh --rounds 20 --mode mixed
```
