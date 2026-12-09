# L1 GenUI AST lane (`haipro.genui-ast/1`)

The L1 lane updates AI cards, negative-one-screen modules, desktop capsules and simple forms without a JS
bundle, a Hermes compile or a React reconciliation of the card body. The JS side diffs two GenUI trees
and sends a compact binary patch; the native side applies it to an immutable node store and updates
only the affected Android Views.

| Piece | TypeScript (`system/agent-app/src/genui/`) | Kotlin (`modules/taku-agent/android/.../bridge/genui/`) |
| --- | --- | --- |
| Protocol, limits, prop schema | `genuiAstProtocol.ts` | `GenUiAst.kt` |
| Binary codec + JSON debug form | `genuiAstCodec.ts`, `genuiBytes.ts` | `GenUiAstCodec.kt` |
| Diff compiler | `genuiAstCompiler.ts` | — |
| Patch engine | `genuiAstPatch.ts` (`applyFrame`, reference) | `GenUiPatchEngine.kt`, `PersistentNodeMap.kt` |
| Store, trust, timing | — | `GenUiAstStore.kt` (`GenUiAstStore`, `GenUiFrameVerifier`, `GenUiTimingProbe`) |
| Rendering | `GenUiSurface.tsx`, `createGenUiAstBridge` | `GenUiNativeRenderer.kt`, `AndroidGenUiViewAdapter.kt`, `GenUiSurfaces.kt` |
| Native direct lane | — | `GenUiDirectIngress.kt`, `GenUiSurfaces.commitDirectBytes` |

Module surface: `TakuAgent.genuiAstCommit(surfaceId, frameBase64)` returns
`{ok, revision, commitUs, decodeUs, applyUs, changes}` or `{ok:false, code, revision}`;
`genuiAstReset(surfaceId)`; `genuiAstStats(surfaceId)` (probe p50/p95/p99 and rejection counts).
The native view `GenUiSurfaceView` (`surfaceId` prop, `onAction` event) renders a surface. Every commit and every
reset bumps the store's monotonic generation and notifies listeners inside the store lock; the renderer
drops events not newer than what it shows, applies a diff incrementally only when it is the immediate
successor of the screen's generation (otherwise it re-mounts from that event's snapshot), and clears its
views on reset. `genuiAstCommit` refuses base64 longer than 349,528 chars (a 256 KiB frame) before decoding.

`TakuAgent.genuiAstCommitBytes(surfaceId, Uint8Array)` is the same lane without base64 (JSI copies the typed
array into a `ByteArray` once) and returns the same JSON. `createGenUiAstBridge` prefers it when the native
module has it and then encodes in-process frames without the SHA-256 trailer (see Trust); otherwise it falls
back to `genuiAstCommit` with the trailer. `GenUiSurface` commits in a layout effect, so a tree change reaches
the store in the same React commit that mounts or updates the host view, not one frame after the paint.

### Native direct lane

Producers that run in the app process but outside the JS bundle (broker push, a remote-node relay, a system
service) call `GenUiSurfaces.commitDirectBytes(surfaceId, frameBytes, trustAnchors)`, or
`GenUiDirectIngress.system().commit(surfaceId, frameBytes)` with anchors read once from
`/system_ext/etc/haipro/genui-trust.json` / `/product/etc/haipro/genui-trust.json` (M1.1 trust-file format,
a key separate from the hot-bundle key). Bytes go straight to verify → decode → store on the caller's thread;
mounted `GenUiSurfaceView`s get the diff as an asynchronous main-looper message, so a commit that lands while
a traversal is pending joins that frame instead of waiting behind the sync barrier. No JS thread, no base64.

A surface has one writer lane (`js` or `direct`, see `genuiAstStats().origin`): the first successful commit
claims it, a commit from the other lane is refused with `WRONG_ORIGIN` until `genuiAstReset`. A refused frame
claims nothing, so a forged direct frame can never take a JS surface away.

## Tree model

A tree is a flat map `nodeId → {type, props, children}` plus a root id, the same shape as a json-render
`Spec` (`treeFromSpec` converts one, moving `on` into props). Node ids match `[A-Za-z0-9_.:-]{1,64}`.
Every node has at most one parent, only containers have children, and depth from the root (root = 1)
is at most 32.

| Primitive (wire tag) | Container | Props besides `style`, `on`, `testId` |
| --- | --- | --- |
| `Box` (1) | yes | — |
| `Row` (2) | yes | `gap` number, `align`, `justify` string, `wrap` bool |
| `Column` (3) | yes | `gap`, `align`, `justify` |
| `Text` (4) | no | `text`, `variant`, `tone` string, `maxLines` int 0–1000 |
| `Metric` (5) | no | `label`, `unit`, `tone` string; `value`, `delta` string or number |
| `Progress` (6) | no | `value` number 0–1, `label`, `tone` |
| `Badge` (7) | no | `text`, `tone` |
| `Button` (8) | no | `label`, `variant` string, `disabled` bool |
| `List` (9) | yes | `gap` number, `ordered` bool |
| `Divider` (10) | no | `inset` number |

- `style`: map of `[A-Za-z][A-Za-z0-9_]{0,31}` → string (≤ 64 chars, usually a token such as
  `$space.md`, `$tone.positive`, `$radius.lg`, `$surface.card`), finite number (dp) or bool.
- `on`: declarative actions only, `{press|longPress: {action: "[a-z][a-z0-9_.-]{0,63}", params?: map}}`.
  The host decides what an action means; nothing from a frame is executed.
- Any other key is refused (`UNKNOWN_PROP`). `null` is a legal value and renders as the default.

## Ops

| Op (tag) | Payload | Meaning |
| --- | --- | --- |
| `SET_ROOT` (1) | id | Must be the first op. Empties the tree and names the root: the frame is a snapshot and its `base` is ignored. |
| `UPSERT_NODE` (2) | id, type, props, children | Creates or replaces a node. New children must be detached (single-parent rule); dropped children must be removed or re-attached in the same frame. |
| `PATCH_PROPS` (3) | id, set map, unset keys | Merges `set`, deletes `unset` (disjoint). O(1) on the node. |
| `REMOVE_NODE` (4) | id | Removes the node and its subtree and drops it from its parent. The root cannot be removed. |
| `REORDER_CHILDREN` (5) | id, children | Replaces the child list (same rules as `UPSERT_NODE` children). |

A frame applies atomically. Ops run on a copy-on-write working tree; then only touched nodes are
validated (children exist, single parent, containers only, no orphans, no cycles, depth ≤ 32 by walking
at most 32 parents, ≤ 4096 nodes). Any violation refuses the whole frame and the current snapshot stays.
A non-snapshot frame must have `base` equal to the store's revision (`STALE_BASE` otherwise, and the
bridge resends one snapshot); the store moves to `target`.

The compiler keeps a node *stable* when it has the same parent in both trees and that parent is stable
(the root is stable when both trees share it). Stable nodes get `PATCH_PROPS` / `REORDER_CHILDREN` (or
`UPSERT_NODE` on a type change); everything else is removed at the top of its dead region and re-created
parents-first. If that is not smaller than a snapshot, the snapshot is sent.

## Wire format

```
"H" "G"  version=1  flags(bit0 SHA-256 trailer, bit1 Ed25519 trailer; other bits refused)
varuint base   varuint target            (0 ≤ base < target ≤ 2^32-1)
varuint nStrings  { varuint byteLen, UTF-8 bytes }*     string table, first-use order
varuint nOps      { u8 op, varuint idRef, payload }*
[32 bytes SHA-256 of everything before it]
[8 bytes key id = SHA-256(SPKI)[0..8] , 64 bytes Ed25519 over everything before it]
```

Values: `0` null, `1` false, `2` true, `3` uint varuint, `4` negative int as varuint(−1−n), `5` float64
little-endian, `6` string ref, `7` list (count, values), `8` map (count, {keyRef, value} with keys strictly
ascending). Props maps use the same key ordering. Children and unset keys are lists of string refs.

Canonical form, enforced by the decoder (`NONCANONICAL`) so that one frame has exactly one byte encoding
and the TS and Kotlin encoders agree byte for byte:

- varints are minimal LEB128, at most 8 bytes;
- integers within ±(2^53−1) are always `uint`/`nint`, never float64; other numbers must be finite;
- map keys and unset keys are sorted by UTF-16 code units (JS `<`, Kotlin `String.compareTo`);
- strings are strict UTF-8 (overlongs, surrogates and lone surrogates are refused, not replaced).

Limits: frame ≤ 256 KiB, depth ≤ 32 (tree and value nesting), ≤ 16384 ops, ≤ 65535 strings of ≤ 16 KiB,
≤ 1024 children or list items, ≤ 64 props per map, prop strings ≤ 4096 chars.

## Trust

`GenUiFrameVerifier` follows the M1.1 hot-bundle model: key id `ed25519:<first 8 bytes of
SHA-256(SPKI) in hex>`, keys only from `TrustAnchors` loaded from read-only locations. Surfaces fed by the
app's own JS (`GenUiSurfaces`) require the SHA-256 trailer only, because that JS bundle is itself verified
by the hot-bundle safety belt; a surface fed from outside the process sets `requireSignature`. A frame that
carries a signature is always checked.

Per-lane policy (`GenUiAstStore.commit(bytes, policy)`):

| Entry | Policy | Unsigned frame | SHA-256 trailer |
|-------|--------|----------------|-----------------|
| `genuiAstCommit` (base64, JS) | `INTEGRITY_ONLY` | accepted | required |
| `genuiAstCommitBytes` (JS) | `IN_PROCESS` | accepted | optional: same trust domain as the bundle, and the bridge cannot corrupt bytes the digest would catch; checked when present |
| `commitDirectBytes` (native) | `signed(trust)` | `SIGNATURE_REQUIRED`; no anchors at all → `NO_TRUST_ANCHORS` | optional (the signature covers it) |

The JS side skips the digest only for frames it hands to `genuiAstCommitBytes`; an explicit `sha256` or
`sign` option always wins.

Reason codes are identical on both sides: `TOO_LARGE TRUNCATED BAD_MAGIC BAD_VERSION BAD_FLAGS BAD_VARINT
BAD_STRING BAD_REF BAD_OP BAD_TYPE BAD_VALUE NONCANONICAL TRAILING_BYTES TOO_DEEP LIMIT BAD_ID BAD_PROP
UNKNOWN_PROP BAD_ACTION BAD_REVISION STALE_BASE MISSING_NODE MISSING_CHILD MULTI_PARENT DUPLICATE_CHILD
LEAF_CHILDREN ORPHAN CYCLE NO_ROOT REMOVE_ROOT SHA_MISMATCH SHA_REQUIRED SIGNATURE_REQUIRED UNTRUSTED_KEY
BAD_SIGNATURE`. Native-only surface codes: `BAD_SURFACE BAD_BASE64 WRONG_ORIGIN NO_TRUST_ANCHORS`.

## Cross-language fixture and timing

`system/agent-app/scripts/genui-ast-fixtures.mjs` writes
`modules/taku-agent/android/src/test/resources/genui/cases.json`: TS-compiled snapshot and patch frames
for 14 card edits, 23 malformed frames, 14 tree-invariant violations and an Ed25519-signed frame from a
fixed test-only key. `npm test` fails when the file drifts from the compiler (`--write` regenerates it);
`GenUiCrossLanguageTest` requires Kotlin to re-encode every frame to the same bytes, reach the same tree
and refuse with the same code.

`GenUiTimingProbe` records Commit (decode + verify + apply) and the UI-thread render per frame in
microseconds. `GenUiCommitBenchmarkTest` runs 1,000 single-node patches against a 505-node feed and
writes `build/genui-ast-bench.json`. JVM numbers only show the logic is cheap; device performance claims
follow the hot reload contract (Pixel 9, Commit and Photon lanes, n ≥ 20).
