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
