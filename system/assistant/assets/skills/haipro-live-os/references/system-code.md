# LiveOS service code

Use this lane to create a service or change an existing owner's behaviour, including when no window is
mounted. Check the installed device. No area on Home, active conversation, React tree, app
launch or foreground screen is needed. Use a normal answer when the user only wants to know
what a service currently does. Do not attach a permanent rule to an informational request.

## Inspect the owner

Run the following in the authorized phone shell. Read JSON from `Bundle.result`. Check `ok`
before using `result`. Shell, system, root and trusted platform callers use the system path.
Other apps require the central App Permission Center grant `taku.root`. The host rechecks an
untrusted publisher's identity and grant. Do not grant access, enable notification listening,
change the network, or relax recovery to force an outcome.

```sh
service_call() { content call --uri content://org.agentos.agent.systemcode --method "$1" --arg "$2"; }
service_call list '{}'
service_call guide '{}'
service_call status '{"target":"notifications.order"}'
service_call snapshot '{"target":"notifications.order"}'
service_call read '{"target":"livedata.resolve"}'
```

`list` returns installed targets, global enablement and process id. One target has one current
implementation. `status` reports revision, whether code is active, owner availability, fact
epoch, commit sequence, verification, rollback count and diagnostic error. `read` also returns
the installed source, accepted output when verified, and the actual owner decision as
`effective` if observable. `snapshot` provides the current minimal input under `facts`.
A verified empty response does not establish an effect on a nonempty workload.

## Edit only the requested behaviour

Write a pure, synchronous JavaScript function expression receiving the facts. No imports,
shell, Android objects, callbacks, network, timers or UI are available. Every evaluation
has a new isolated interpreter. Return one JSON object. Limit source to 3–32768 characters
and 49152 UTF-8 bytes. Recompute against each new input. Never hard-code the current IDs,
number of items or expected answer. Handle zero and one input, ties, expiry and removal.

- `notifications.order` receives `{items:[{id,time,ongoing,clearable,category}]}`. IDs are
  integers within this single snapshot, in built-in order. Time is the actual post time in
  Unix milliseconds. Category is a standard system category or null. No notification body,
  app name, real key, action, sender or reply text is exposed. Return `{order:[...]}` containing
  every current ID exactly once. The service protects the visible first-page set. Inspect the
  normalized order returned by the owner. This controls Taku's notification listener projection.
  It does not change the platform NotificationManager, suppress messages, reply or dismiss.
- `livedata.resolve` receives `{conflicts:{topic:{app:{at,ttlMs},broker:{at,ttlMs}}}}`.
  Only names and timestamps of currently overlapping live entries are present. Values never
  enter the interpreter. Return `{choices:{topic:"app"}}` or use `"broker"` per topic.
  Omit any conflict that should keep the built-in newest-value rule. On ties the app wins.
  Do not invent topics, extend a TTL, change a value or let a preference affect unrelated
  sources. The decision is applied by the native LiveData merger.

## A real consumer in another process

`assistant.threadOrder` controls the order returned by the signed Assistant gateway
`listThreads` and `manageAssistant` operation `threads/list`. Query the real directory first.
The broker retains the original set of threads, all content, read markers, task state and
primary selection. The Assistant validates every position before mapping back to the original
rows. An explicit UI search, project, local/external merge or sort may affect final display.

```sh
content call --user 0 --uri content://org.agentos.assistant.open-access --method manageAssistant --arg '{"operation":"threads/list"}'
service_call status '{"target":"assistant.threadOrder"}'
service_call snapshot '{"target":"assistant.threadOrder"}'
```

Each eligible list supplies `{items:[{id,updatedAt,createdAt,unread,active,main}]}`. Here id
is a temporary integer position in the native list. Times are Unix seconds, with zero for
unavailable values. Names, real IDs and conversation text stay with the Assistant. Return
`{order:[...]}` containing every current position exactly once. Make ties stable. Include
both the fresh `activation` string and `base` revision for any write or probe, even when
this owner is used alone. `INVALID_THREAD_ORDER` means the result is not a full permutation.

Only the Assistant may offer real facts using its process-bound Binder session. Do not try
to impersonate that consumer. `ASSISTANT_NOT_READY` means its facts are unavailable. Wait
for an ordinary list read. An unresolved primary selection, empty or oversized list (over
128 rows), a timeout or invalid output keeps the native order. Do not change the primary
thread or create conversations to make a test pass.

After applying or undoing, read the real directory again. For an active revision compare
its `liveOrder.revision` and `liveOrder.activation` to the system-code receipt and compare
the actual positions. A provider's `verified` flag alone only confirms the prepared decision.
On reset to native, `liveOrder` must be absent. Do not copy directory contents into logs.

## Changing linked decisions together

Use a group only if two decisions depend on one another and must have one rollback boundary.
Read `list` first. `linkable` lists compatible owners. `linked` shows reservations.
If either already has an active independent implementation, preserve it. Do not reset another
owner to make room for your change. Per-request targets such as `agy.skillHint` cannot join.

```sh
pair='{"targets":["notifications.order","livedata.resolve"]}'
service_call status "$pair"
service_call read "$pair"
service_call snapshot "$pair"
```

Use the same `targets` array instead of `target` for every operation. Send a single function
with `probe` and `apply`. The function receives one object keyed by the exact target names.
Each value contains that member's usual facts. Return one object containing the exact same
keys, each with its ordinary validated output. A decision can use facts from another member.
Never copy private data into topic names or use cross-service facts to request new privileges.
Preserve the original result when the requested condition is absent. Both permissions and
inputs must be available. Do not grant notification access in order to make a test work.

For `probe`, `apply`, `undo` or `reset`, include the latest group `revision` as `base` and
the exact `activation` string returned by group status. The same revision can be activated
again after a fault. `STALE_ACTIVATION` requires reading status and reconsidering current
intent. `OWNER_IN_USE` means an overlapping independent or linked program owns a member.
`INVALID_TARGETS` means an unknown, repeated, incompatible or mixed target specification.
`INCOMPLETE_OUTPUT` means missing, malformed or extra member outputs. `OWNER_RECOVERY_REQUIRED`
means the affected signed store or its ownership proof needs independent recovery. Check
`list.recoveryRequired`. Do not delete or regenerate keys or silently replace an affected slot.

Check both decisions together via `read.effective` and compare the actual service results.
Individual reads during a linked program are refused. After undo to the built-in behaviour,
check the independent owners again. A fault can return both decisions to native behaviour
while the previous signed implementation is recomputed. This commitment is inside the
TakuAgent process. It does not attest simultaneous frames, OS-wide notification control,
or delivery to independently running consumers.

## Changing agy's own decisions

`agy.skillHint` is a per-request function. It recommends one installed skill for a later
main-chat turn. It cannot install skills, grant access, force a tool call or change the
already composed turn. The broker keeps the chat session, queued work and user selections.
Only a confirmed main composer submission with no manual selection is eligible. When the
main thread is unknown, or for another conversation, event wake or background job, the
broker keeps its built-in behaviour. A folded follow-up uses its carrier's input.

1. Run `service_call read '{"target":"agy.skillHint"}'`. Require both an updated TakuAgent
   and a compatible TaskBroker. An installed provider alone does not establish broker support.
2. Write a pure function accepting `{prompt,skills,builtin}`. The bounded prompt is private
   user text, skills is a list of up to 128 enabled names, and builtin is an eligible name or
   null. Return exactly `{skill:name}` for an offered name, or `{skill:null}` for no suggestion.
   Return the existing decision outside the requested scope and null on an empty catalog.
   Never echo, persist or encode private text in the result. The app isolates each evaluation.
3. The snapshot is an empty interface check. For `probe` add your own synthetic `facts`
   containing all three fields to the flat request. Cover matches, unrelated inputs and
   absent skills. Never use a prior user's message as a test fixture. Apply and undo by
   exact base revision as below. Longer prompts (over 4096 UTF-8 bytes), requests over
   16384 bytes, service unavailability or a 750 ms broker deadline use native behaviour.
4. For `mode=perRequest`, `ready` reports the listener and signed implementation.
   `evaluations` counts completed computations and may include a late answer. The provider
   leaves `verified=false`. Confirm the next authorized task at the broker. Read only its
   carrier's `/data/local/agentos/runtime/tasks/<taskId>/runtime-info.json` if accessible.
   Require `skillHint.origin=program`, exact `revision`, expected `skill` and
   `skillHint.promptWritten=true` after completion. This proves an ACP write. Check the
   turn result independently before claiming a skill was followed. Absence of a write
   receipt is inconclusive. If the file is inaccessible, report the missing evidence.
5. `INVALID_ARGUMENTS` means bad test facts. `INVALID_SKILL` means a suggestion outside
   the catalog or wrong shape. `BROKER_BIND_FAILED` means the listener could not open.
   Inspect `status` and retry `verify` when the endpoint is available. Never grant access,
   kill a service or install a host to manufacture a successful turn.

## Trial, verification and recovery

1. Inspect the existing code and use the exact revision as `base`. Keep unrelated rules intact.
   Build one flat JSON object with `target`, `base`, and `source`. Encode safely using JSON.
2. Send `service_call probe "$(cat request.json)"`. Check `trialOnly`, `epoch` and the
   validated output. A probe cannot commit, advance service actions or send a notification.
3. For an authorized edit send `service_call apply "$(cat request.json)"`. The service
   checks the signed inactive slot and publishes against the current input. Inspect the ack.
   Re-read via `verify` with `{target}`, which re-evaluates current facts. Compare the actual
   `effective` result and check the same process. If facts are unavailable, report this.
   Installation and process restart are separate maintenance operations, never a substitute.
4. For an explicit undo send `undo` with `{target,base}`. Use `reset` with the same arguments
   to restore the built-in implementation. Check `active:false` after reset and inspect the
   owner's decision. Reversing code never deletes source notifications or data bus records.

`STALE_REVISION`, `INPUT_CHANGED` or `PENDING_CHECK_STATUS` require re-reading the actual
state before retrying. `NOTIF_PERMISSION`, `NOTIF_DISCONNECTED`, `OWNER_UNAVAILABLE`,
`RECOVERY_LOCKED` and `PERMISSION_DENIED` must be respected. `NOTIF_ORDER_INVALID`,
`LIVEDATA_RESOLUTION_INVALID`, `REGION_EVALUATION`, `REGION_TIMEOUT` or `INVALID_SOURCE` indicate
an invalid result, runtime or compilation failure. Never retry a quarantined version unchanged.
`NOTHING_TO_UNDO` or `INVALID_UNDO` cannot be bypassed by synthesizing a prior version.
Use the independent rescue path if the owner cannot recover. Other system services, binaries,
Android Framework and kernel code remain outside this specific execution interface.

## Phone-created services and runtime policy

Check `list` for `servicesMethod` and `runtimeTargets` first. Use `services` to read the
current signed service directory. On older builds report unavailable features. This is the
systemcode provider in the installed Taku Agent. It does not require a separate test package.

```sh
service_call services '{}'
service_call status '{"target":"service.notes"}'
service_call state '{"target":"service.notes"}'
service_call invoke '{"target":"service.notes","name":"collect","data":{"topic":"sample"}}'
```

Only invoke a command the user wants executed and which is present in the live directory.
Choose an unused name matching `service[.][a-z][A-Za-z0-9_.-]{0,47}`. For each change,
read the current revision, then submit a synchronous JavaScript function expression as a
JSON string in `{target,base,source}` to `probe`, then `apply`. The base for a new name is
`builtin`. A signed tombstone has its own revision. Check status even after an undo.
No network, files, timers or Android callbacks are available inside the function.

- For input `{kind:"describe"}` return `{commands:[...],events:[...]}`. Names are unique
  within each list, maximum 24. Command names begin with a lower-case ASCII letter, then
  up to 47 ASCII letters, digits, dots, underscores or hyphens. Event names use the service
  name grammar. Subscribers share the service namespace. Do not send secrets.
- For `{kind:"command"|"event",name,data,state}` return `{state:object}` and optionally
  `view` (string) and `emit:{name,data}`. Initial state is an empty object. Keep the total
  output within 8192 UTF-8 bytes. Use a probe with optional `facts` to test a single function
  without delivery. Probe does not verify a whole chain.
- `invoke` sends a command. Read actual versions in `steps`, delivery decisions in `routes`
  and the committed facts with `state`. Only a successful tree commits its state, in one
  local transaction. Up to 12 steps, depth 5 and 49152 bytes of result. A timeout leaves
  receipt delivery uncertain. Read state before retrying. Undo affects code, including the
  subscription list, and retains facts. Use `reset` only for a requested removal.
- `runtime.dispatch` is the runtime's event delivery function. It receives
  `{event,sender,targets}` with the eligible service names, without payloads. Return
  `{targets:[...]}` using an ordered subset, never duplicates or other destinations.
  Default delivery visits all subscribers in sorted order. A change can affect unrelated
  events. Preserve their original targets. Verify the actual service command before and
  after publication, including state of destinations excluded by the policy.
- `agy.context` is a pure decision on an eligible new main chat submission. Receive
  `{prompt,style}` and return exactly `{style:"concise"|"detailed"}`. Use synthetic input in
  probes. The real invocation is private to Assistant. The function cannot write a prompt,
  grant permissions, change a model, persist context or call services. Explicit style
  settings win. Non-main turns, follow-ups, panel work, invalid or oversized input (4096
  UTF-8 bytes), and unavailable or slow policies retain the original setting. A policy
  cannot affect a turn already submitted. Use a subsequent authorized message, then call
  `content call --uri content://org.agentos.assistant.open-access --method readTaskDetail --arg '{"taskId":"ID"}'`.
  Only inspect `liveAgyContext` for revision, baseStyle and style. Absence means unconfirmed.
  This is a submission receipt. Do not claim that a model obeyed the style from it.

Read each installed target with `read`. For `undo` and `reset`, pass `{target,base}` with
the exact live revision. If a competing update wins, expect STALE_REVISION and inspect the
new code. SERVICE_LIMIT means the active directory is full. UNKNOWN_COMMAND, INVALID_EVENT,
INVALID_STYLE and INVALID_ROUTE require correcting the source or request. On CHAIN_LIMIT,
SERVICE_BUSY, SERVICE_TIMEOUT or PENDING_CHECK_STATUS, check the actual versions, state and
rollback counters before deciding what to do next. Never turn off quarantine or recovery.
