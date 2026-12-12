# LiveOS object capabilities

Use the same open-access provider as other LiveOS actions on the unlocked owner profile.
Check support before using a new command. Only use an operation listed as available.

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method livecap/describe
content call --uri "$D" --method livecap/status
content call --uri "$D" --method livecap/receipt --arg '{"requestId":"my-edit-1"}'
```

- `describe` lists the protocol version, method names and availability. `status` reads the active root revision, sequence and count.
- `receipt` takes exactly one of `operationId` and `requestId`. Use the original key after a timeout. The last 256 successful local root transactions retain receipts. `RECEIPT_NOT_FOUND` does not prove a change never happened. Read the current revision before considering a new request.
- Read both the outer provider status and the inner result. An inner `ok:false` has `code`. `LIVE_CAP_NOT_READY` means this broker does not implement that operation. `USER_UNAVAILABLE`, `USER_LOCKED` and `CALLER_SCOPE_UNSUPPORTED` mean this caller or user cannot use the owner store. `STORE_DAMAGED` or `BASE_INCOMPATIBLE` require recovery, do not overwrite the file.
- A committed activation confirms a local root revision. Empty targets and `acceptance:not_applicable` give no evidence that a particular screen was displayed. For source versions and cross-lane changes use `liveui/status` and `evolve/status` separately.

## Owner tasks and data-only plans

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method livecap/list --arg '{"type":"task","limit":20,"offset":0}'
content call --uri "$D" --method livecap/resolve --arg '{"type":"task","selector":{"source":"phone","brokerTaskId":"101"}}'
content call --uri "$D" --method livecap/plan --arg '{"requestId":"p1","scope":"type","expectedRootRev":"r0","definition":{"schema":"haipro.live-capability/1","abi":1,"capId":"task.detail","targets":{"type":"task","arity":1},"steps":[{"id":"view","kind":"project","show":"elapsed"}]}}'
```

Use actual IDs and the root read from `status`. Task listing follows Fusion's recent window, not a complete archive. Limit 1 to 50. Probes and event proposals are excluded. `get {objectRef}` or `resolve {selector:{threadId}}` re-checks the source. Do not guess when `OBJECT_AMBIGUOUS`. A missing `runRef`, expired source or remote summary does not prove a complete answer.

A plan is valid for five minutes or until a root change, eviction or broker restart. `preview {planId,planDigest}` returns the declaration and previous state without applying it. `apply {requestId,expectedRootRev,planId,planDigest}` commits by compare-and-swap. Use a fresh request ID for a new intent. A repeated ID with different intent fails with `IDEMPOTENCY_CONFLICT`. If `REV_CONFLICT` or `PLAN_STALE` occurs, read the current state and recompute. `state` and `inspect` take `capId`. `disable` and `enable` require `capId,requestId,expectedRootRev`. `snapshot` returns active definitions and `changes {seq}` returns unchanged when current. Closed projections support elapsed, progress or compact for a single task. `WRITE_CONFLICT`, `DEPENDENCY_CYCLE` or `DEPENDENCY_CONFLICT` leave the prior graph intact.

## Capability history and task pairs

`history {capId}` lists revisions newest first. `diff {capId,fromRev,toRev}` reads the two definitions.
`undo {requestId,expectedRootRev,capId,targetRev?}` changes only one capability. Omit targetRev to undo the
latest change. A return to `absent` is allowed only while that version is retained. `export {capId}` returns a
declaration. `import-preview {definition}` checks it against local dependencies. Use plan/apply separately to
install it. After rescue, a plain undo must not cross the clean boundary. Use an explicit retained revision and the
current root to restore a specific definition. Restoration does not restart stopped work.
A recovery snapshot with `readOnly:true` must not be used to start an action.

For two independent local runs, call `list` and obtain both objectRef and runRef for each. When asked to add
comparison, use `plan` as above with the following data-only definition. Use `inherit` instead of `defer`
to leave individual completion notices enabled.

```json
{
  "schema":"haipro.live-capability/1","abi":1,"capId":"task.compare",
  "targets":{"type":"task","arity":2,"distinctRuns":true},
  "requires":["task.terminal.v1","task.result.v1","task.region.v1"],
  "dependsOn":[],"writeSet":["task.region.compare","group.completion"],
  "steps":[
    {"id":"wait","kind":"allTerminal","inputs":["left","right"]},
    {"id":"diff","kind":"compareClaims","after":["wait"],"coverage":"full"},
    {"id":"view","kind":"project","after":["diff"],"show":"differences","equal":"oneLine"}
  ],
  "notify":{"memberDone":"defer","needs":"inherit","failed":"inherit","groupDone":"once"}
}
```

After installation read `status.active["task.compare"].revId`. The type does not pair tasks automatically.
These values are placeholders. Replace them with the exact identifiers returned for this device.

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method livecap/invoke --arg '{"requestId":"pair1","expectedRootRev":"<root>","capId":"task.compare","revId":"<revision>","targets":[{"objectRef":"<a>","runRef":"<runA>"},{"objectRef":"<b>","runRef":"<runB>"}]}'
content call --uri "$D" --method livecap/group/get --arg '{"groupId":"<group>"}'
content call --uri "$D" --method livecap/group/get --arg '{"groupId":"<group>","member":0,"offset":0}'
```

- `invoke` returns `detail.groupId`. `group/get {}` is the index. Suppression is not confirmed until Home
  acknowledges both member identities. The original task surface still owns user questions and failures.
- Sources must resolve to independent local executions. Never treat missing tasks, event proposals, probes,
  delegated summaries, or a second task following the same turn as two full answers. `SAME_RUN`, `STALE_TARGET`,
  `RESULT_INCOMPLETE` and `SOURCE_UNAVAILABLE` require another selection or opening the source.
- The comparison is local. Exact equal text means identical original text only. Structured comparison accepts
  a complete JSON object with a single `claims` array (1–32 entries). Each entry has unique `key`, `scope`,
  `unit` and scalar `value`. Mismatched scope, units or unstructured text differences require review.
  Text pages use member 0 or 1 and a UTF-16 offset. Follow `nextOffset` and match runRef and sha256.
  A changed original withdraws the conclusion from the index and details. A new Fusion projection
  will no longer offer that comparison or defer its members. This does not cancel an already shown notification.
- `group/stop` and `group/retry` take `groupId,expectedGeneration,expectedRootRev,requestId`. Stop only the
  grouping. Retry rechecks partial results and never resubmits tasks. The wait limit is ten minutes from
  binding. At most 16 live slots and the latest 32 retired views are retained. If full, release an active
  group only when the owner requests that change.
- To edit one group's display pass `scope:"instance"`, `bindingId` (group ID), `expectedGeneration`,
  `expectedRootRev` and a unique `requestId` to `plan` with `edit:{"stepId":"view","field":"show","value":"all"}`
  (or `differences`). Apply using the same binding and versions, a new request ID and the returned plan ID
  and digest. Instance `undo` takes the same binding and expected versions, without a plan. It restores the
  previous display only. The calculation and source tasks are unchanged.

See [screenshot references](livecap-screenshot.md) and [native render evidence](livecap-targets.md).
