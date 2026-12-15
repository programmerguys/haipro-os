# policy/* — 系统策略表热下发 (Live Policy Bus)

Policy tables (`haipro.policy/1`) change how the phone behaves without a new APK: SystemUI / Launcher3 /
system_server ports, and the builtin `home.minusone.ime-focus` table (still accepted by the kernel, but inert: Home's
-1 page, the only host that read it, was removed). The broker is the only writer. It checks a table with the
same kernel the hosts run, numbers it, hands it to the process that owns its port, waits up to 50 ms for that
process's receipt, then keeps it (truth + the last 16 versions). A host tries a new table for `trial.ms` (default
3 s) and rolls itself back on a fault; `pin` keeps a table even then.

Call each action with `content call --uri content://org.agentos.assistant.open-access --method <action> --arg
'<flat fields below as JSON>'` (for example `--method policy/status`). See "How to call" in [../SKILL.md](../SKILL.md).

## Actions

| Action | Fields | Answer |
| --- | --- | --- |
| `policy/ports` | — | `ports[]`: `id`, `host`, `kind`, `abi` |
| `policy/list` | — | `tables[]`: `id`, `kind`, `seq` (0 = built-in), `digest`, `hosts.<host>.{state, seq, inSync, pending}` |
| `policy/get` | `id`, optional `seq` | `table` (the JSON), `source` (`bus` / `history` / `builtin`), `seq`, `digest`, `history[]` (seqs kept) |
| `policy/lint` | `table` | `{ok:true, id, kind, digest, rules}` or `{ok:false, code, detail}` — never changes anything |
| `policy/put` | `table`, optional `trialMode` (`auto` / `pin`), `trialMs` (100–600000), `note` | `seq`, `digest`, `trial`, `hosts.<host>.{state, code?, applyMicros, ackMicros}`, `unchanged` when nothing changed |
| `policy/revert` | `id`, optional `to` (a seq) | like `put`, plus `revertedTo`. Default: the newest earlier version whose content differs |
| `policy/reset` | `id` | `hosts.<host>.state` = `reset`: the host is back on its built-in table |
| `policy/status` | optional `id` | per table: `truth`, `builtinDigest`, `hosts.<host>` = the host's receipt (`state`, `seq`, `inSync`, `lastOffer`, `faults`, `dispatches`) |
| `policy/trace` | `id`, `host`, optional `limit` (1–4096, default 64) | `records[]`: `tMs`, `event`, `arg`, `before`, `after`, `rule`, `ops[]` |
| `policy/replay` | `id`, `host`, `table` (the candidate) | the host's trace through the table it ran and through the candidate: `consistent`, `firstDivergence`, `diverged[]`, `faults[]` |

`table` is a JSON object or a JSON string. Leave out `bus`: the broker writes that section (a `bus.trial` you put in
is kept when `trialMode` / `trialMs` are not given).

## Host states in an answer

- `applied`: running it now, on trial. `committed`: trial passed. `ignored`: the host already runs that content.
- `rejected` + `code`: the host refused it (`POLICY_QUARANTINED` means it rolled this exact table back before:
  put it again with `trialMode: "pin"` only on purpose). `reverted` + `code`: it rolled back by itself.
- `delivered` + `receipt: "timeout"`: handed over, no receipt within 50 ms. Not an error; `policy/status` shows the
  receipt when it comes.
- `pending`: the app has never run, so it has no `live_policy/` yet. The broker delivers by itself when it appears.
- `failed` + `POLICY_HOST_DIR_UNSAFE` / `POLICY_HOST_DIR_CHANGED`: the host directory is a link, has a foreign owner,
  or was swapped during delivery. Nothing was written elsewhere. Tell the owner; do not retry in a loop.

## Recipes

- Change a table: `policy/get` → edit → `policy/lint` → `policy/put` (with a `note` that says why). Then
  `policy/status` after the trial to see `committed`.
- "撤销刚才的策略改动" → `policy/revert` with the `id`. "恢复默认" → `policy/reset`.
- "键盘为什么又闪了" → `policy/trace` (`host: "agent"`, `id: "home.minusone.ime-focus"`), read the last records;
  test a fix with `policy/replay` before `policy/put`.

## Errors

The refusal message starts with a stable code: the kernel's table codes (`POLICY_JSON_INVALID`,
`POLICY_FIELD_UNKNOWN`, `POLICY_PORT_ABI`, …) and the bus's own: `POLICY_ARG_INVALID` (a field), `POLICY_PORT_UNKNOWN`
(no such port compiled in), `POLICY_HOST_UNKNOWN`, `POLICY_SEQ_UNKNOWN` (not among the 16 kept),
`POLICY_TABLE_UNKNOWN`, `POLICY_TRACE_UNAVAILABLE`, `POLICY_SYSPROP_VALUE` (a system_server value properties cannot
hold), `POLICY_BUS_FAILED` (a broker fault: report it). A refused call changed nothing.

From the Mac: `scripts/haipro live policybus put|status|list|revert|reset|trace|replay` (`--via inbox` for `put`).
