# Live-OS policy kernel (`haipro.policy/1`)

The policy kernel takes a policy out of compiled code and puts it in a small, versioned table that a host process
can swap in a few milliseconds. The host keeps the mechanism: the events it reports and the ops it performs. The
table holds the decisions. This page covers what landed in PR A1: the kernel, the table formats, the first port
(soft-keyboard focus on the -1 page), replay, and the host CLI. Later PRs wire it in: A2 runs `ImeFocusProxy` on it
and A3 adds the broker bus. The design contract is spec §1.2–§1.5 and §1.8.

## Where things are

| Path | What |
| --- | --- |
| `system/live-kernel/java/com/haipro/live/policy/` | the kernel: pure Java with no `android.*` imports, compiled into TakuAgent, the broker jar and the host CLI |
| `spec/live-policy/policy.schema.json`, `port.schema.json` | JSON Schema for tables and ports (documentation; the kernel's checks are the authority) |
| `spec/live-policy/ports/<id>.json`, `tables/<id>.json` | a port spec and its built-in table |
| `spec/live-policy/builtins.json` | which ports are embedded in `Builtins.java` |
| `spec/live-policy/fixtures/` | the pre-#143 table, the #142 trace, and the malformed corpus with its expected codes |
| `system/live-kernel/tests/`, `test.sh` | host tests (JDK 17, no JUnit, no network) |
| `flavors/haipro/liveos/cli/policy.py` | `scripts/haipro live policy …` |

## Three kinds of table

| Kind | Holds | Read by | First users |
| --- | --- | --- | --- |
| `fsm` | states, flags, ordered rules per event | `FsmMachine` | `home.minusone.ime-focus` (A2) |
| `params` | typed, bounded values | `ParamsView` | touch handoff, -1 motion (later PRs) |
| `decision` | ordered rows that map inputs to an output enum | `DecisionTable` | island lock-screen exposure (C1) |

A **port** (`haipro.policy-port/1`) is compiled into the host. It declares what a table may use: states, events
and ops for `fsm`; parameters with type, range and default for `params`; inputs and outputs for `decision`. Its
`abi` number locks that set, and the kernel refuses a table written for any other abi.

An `fsm` table has no loops, no arithmetic and no expressions. A rule is a set of conditions (`state`,
`stateNot`, `arg`, `argNot`, `flags`) that must all hold, plus `set`, `goto` and up to 8 ops. For one event, the
first rule that matches wins; if none matches, nothing happens. `set` and `goto` take effect together, before
the ops run. An event dispatched from inside an op or the observer waits in a 16-slot queue (run to completion).

## Rules the kernel enforces

These choices are not spelled out field by field in the spec, so they are recorded here:

- **Unknown keys** are refused everywhere except under `meta` (`POLICY_FIELD_UNKNOWN`).
- **`state` and `stateNot` together** mean "in `state` and not in `stateNot`". If no state is left, the rule
  could never fire, so the table is refused (`POLICY_STATE_UNKNOWN`). An `arg` equal to its own `argNot` is
  refused too (`POLICY_ARG_INVALID`).
- **Argument types follow the port.** A `none` event takes no `arg`, `argNot` or `"$arg"`. A `bool` event takes
  0 or 1 (at dispatch, any non-zero value counts as 1). An `int` event takes a 32-bit value. Ops follow the same
  rule: `"op"`, `"op:0"`/`"op:1"`, or `"op:N"`.
- **Indexes come from names, not file order.** Events, ops and flags are numbered in name order, so op masks and
  trace records do not depend on how a file orders its keys. `Builtins` embeds the canonical, key-sorted form.
- **Digest**: SHA-256 of the canonical bytes of the table without its `bus` section (sorted keys, no
  whitespace, exact decimal numbers). Whitespace, key order and the bus stamp do not change it. If
  `bus.digest` is present and does not match, the table is refused.
- **Strict JSON**: the parser refuses malformed UTF-8 (overlong forms, encoded surrogates, truncated sequences),
  a byte-order mark, duplicate keys, lone or reversed surrogates, integers outside 64 bits, numbers that overflow
  to infinity, comments, trailing commas and trailing bytes. Limits: 64 KiB, nesting 8, 8192-character strings,
  32 states, 32 flags, 256 rules, 8 ops per rule. It checks depth before descending, so 1,000,000 `[` cannot
  overflow the stack. `PolicyParser.parse` throws nothing but `PolicyRejected`.

Rejection codes are stable strings that go into receipts unchanged: `POLICY_JSON_INVALID`, `POLICY_TOO_LARGE`,
`POLICY_SCHEMA_UNSUPPORTED`, `POLICY_ID_MISMATCH`, `POLICY_PORT_ABI`, `POLICY_FIELD_UNKNOWN`,
`POLICY_STATE_UNKNOWN`, `POLICY_EVENT_UNKNOWN`, `POLICY_OP_UNKNOWN`, `POLICY_FLAG_UNKNOWN`, `POLICY_ARG_INVALID`,
`POLICY_PARAM_RANGE`, `POLICY_LIMIT`, `POLICY_QUARANTINED`. The javadoc of `PolicyRejected` says which code
covers what. A wrong JSON type or a missing required field is `POLICY_JSON_INVALID`; a value of the right type
but outside its domain is `POLICY_ARG_INVALID`.

## Switching tables at run time

`PolicySlot` is an RCU holder: one volatile read per dispatch. `FsmMachine` picks up a new table at the start of
the next event, never in the middle of one. When it switches:

- If the new table has a state of the same name, the machine stays in it.
- If not, it runs the **new** table's `resetOps`, then enters `initial`. Every op is a port op, so either
  table's `resetOps` would be safe to run; the new table is the one in charge from here on.
- Flags are kept by name. Flags the new table adds start at their defaults.

Kernel faults are a queue overflow (the event is dropped and the machine stays consistent), an op that throws
(the rule's other ops still run), and an observer that throws. Each one goes to the host as a fault on the
active table.

## `PolicyHost`: the host loader

One per process; the Android adapter only forwards file events and implements `PolicyHost.Io`. Directory and
lifecycle follow spec §1.5. Three details were settled in this PR:

- An **unstamped table** (no `bus`, seq 0) is applied whenever its content differs from the active table, so a
  table dropped in by hand still works. A stamped table must have a higher seq than the active one.
- **Deleting `<id>.json`** (this is what `policy/reset` does) returns the port to its built-in table and drops
  `.last_good`, so a restart also comes up on the built-in table.
- **Rollback target** is the previous table if it was committed, else `.last_good`, else the built-in table. A
  table that never finished its trial is not a rollback target. The built-in table is never switched away from
  by faults.

A fault switches the slot on the thread that reported it, which is often the UI thread, with no I/O on that
thread. The quarantine file and the receipt are written later through `Io.schedule`. `Io.schedule` must not run
its task while holding a lock of its own.

## Traces and replay

`PolicyTrace` is a ring of 32-byte records in a heap buffer or a memory-mapped `.trace/<id>.ring`, with a lap
tag in each slot. A reader that copies the file while the host writes skips slots that are mid-write or already
overwritten instead of reading them torn. Its javadoc has the byte layout.

`PolicyReplay.run(trace, port, recorded, candidate)` takes a ring or a JSON trace
(`haipro.policy-trace/1`) and feeds the same events to both tables. It reports whether the recorded table
reproduces what the trace recorded (`consistent`, `mismatches`) and every step where the candidate's resulting
state or ops differ (`diverged`, `firstDivergence`). Replay only has the events, so steps after the first
divergence show what the candidate would do with the same inputs, not what the phone would have reported next.

```sh
scripts/haipro live policy lint spec/live-policy/tables/home.minusone.ime-focus.json
scripts/haipro live policy replay --trace spec/live-policy/fixtures/traces/ime-flash-142.trace.json \
    --recorded spec/live-policy/fixtures/home.minusone.ime-focus.pre143.json \
    --candidate spec/live-policy/tables/home.minusone.ime-focus.json      # firstDivergence 4: the #142 handoff
scripts/haipro live policy diff spec/live-policy/fixtures/home.minusone.ime-focus.pre143.json \
    spec/live-policy/tables/home.minusone.ime-focus.json                  # the #143 fix, rule by rule
scripts/haipro live policy gen-builtins [--check]                         # after editing spec/live-policy
```

The CLI runs `PolicyCli` from the kernel sources. It compiles them once per source digest into
`out/live-kernel-cli/`, using JDK 17 from `$JAVA_HOME` or Homebrew's `openjdk@17`. Exit codes: 0 ok, 1 the check
failed, 2 usage or toolchain error.

## Changing a built-in table

1. Edit `spec/live-policy/tables/<id>.json`. A port change also edits `ports/<id>.json` and bumps `abi` when
   the event or op set changes.
2. `scripts/haipro live policy gen-builtins`
3. `bash system/live-kernel/test.sh`. It fails if `Builtins.java` and `spec/` disagree, or if the ime-focus
   table drifts from `ImeFocusProxy.kt`.

## Tests

`bash system/live-kernel/test.sh` (set `FUZZ_SEQUENCES=1000` for a quick run) covers DoD ①–⑧ of spec §5.2:

| Suite | Covers |
| --- | --- |
| `ImeFocusEquivalenceTest` | ① the 22 event-sequence tests of `ImeFocusProxyTest.kt`, transliterated onto `FsmMachine` + `Builtins`; same names, logs, intermediate assertions and end states; also checks the test names against the Kotlin file |
| `ReplayTest` | ② the #142 trace: the old table revokes focus inside the `hostWindowFocus(0)` that follows the grant; the new table does not; the same with a live-recorded ring |
| `ImeFocusFuzzTest` | ③ 100,000 random sequences per table: no exception, at most 8 ops per dispatch, valid states, and step-by-step equality with a transliteration of the Kotlin (`a1b4bdd1` for the built-in table, `0357a667^` for the old one); queue overflow under re-entrant ops |
| `PolicyParserTest`, `MiniJsonTest` | ④ the malformed corpus (65 `.json` + 7 non-UTF-8 `.bin`), every truncation of a valid table, 50,000 random mutations, deep nesting and long strings |
| `MigrationTest` | ⑤ state kept by name, `resetOps` when the state is gone, flags kept by name, RCU |
| `PolicyHostTest` | ⑥ duplicate seq, quarantine, trial and commit, rollback, three-level start-up, built-in always available, reset, pin, concurrency |
| `BuiltinsTest` | ⑦ `gen-builtins --check` |
| `PolicyBench` | ⑧ JVM p50 for dispatch and for parse + validate, written to `out/live-kernel-host-tests/bench.json`; recorded figures in [`status/A1.md`](status/A1.md) |
| `PolicyTraceTest`, `ParamsDecisionTest` | ring layout, wrap, torn slots, a reader racing the writer; the `params` and `decision` kinds |

The non-UTF-8 fixtures are named `.bin` because `scripts/check_structure.py` reads every tracked `.json` as UTF-8.
