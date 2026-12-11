# The −1 page: run strip, four tabs, "who may interrupt me" (`fusion/rules/*`, `fusion/apps/*`, FM-5)

Swiping right from Home opens the −1 page. **By default it is the classic chat alone** (the same conversation as the
app; `src/fusion/pageMode.ts` `MINUS_ONE_PAGE_MODE = 'classic'`, 刘海 2026-12-10). The run strip and tabs below only show
when that switch is `fusion`; every call in the table still works either way. With the switch on, from the top it shows:

- **The run strip**: one card, a row per task, in this order: needs you (longest waiting first), running (latest
  started first), then the one most recent result of the last hour (done, or 没做完 for a failure). Two rows
  collapsed, five expanded, the rest as 「还有 N 件」, which lists every task. With nothing to show the card is not
  drawn. A needs-you row has one button: the ask's primary option when answering in place is unambiguous (the source
  allows it, at most two options, exactly one marked primary), otherwise 「查看」. 「查看」 opens the app on its
  conversation and calls `fusion/task/open`, so an ended task never lights the notch again.
- **Four tabs**: 聊天 (the same conversation as before, with its draft and position), 应用 (what Taku made: the
  Panel directory), 收藏 (saved items and Notebook's screenshots, searchable), 设置 (who may interrupt me).

The page only shows. It has no badge, no unread count and no sound; it never opens by itself.

## Agent parity

Everything on the page is the same data you can read and the same calls you can make (broker actions, called as
`content call --uri content://org.agentos.assistant.open-access --method <action> --arg '<json>'`):

| The page shows | Read it with | Act on it with |
| --- | --- | --- |
| Run strip rows | `fusion/status` → `tasks` (state, title, origin, progress, needs, result) | `fusion/task/answer {taskId, askId, optionId}`, `fusion/task/open {taskId}` (FM-1, `references/notch.md`) |
| 应用 | gateway action `panels` (`list`, `get`) | `panels` `open`; `fusion/apps/list` (apps installed on their own: none yet) |
| 收藏 | `fusion/saved/list`, `fusion/saved/get` (FM-4, `references/saved.md`) | `fusion/saved/add`, `fusion/saved/delete` |
| 设置 | `fusion/rules/get`, `fusion/rules/recent` | `fusion/rules/set` |

Which tab is open and whether the strip is expanded is the page's own place (state cell `fusion/page`,
`{tab, stripOpen}`); it is not something to change for the user.

## `fusion/rules/*`

| Action | Arguments | Answer |
| --- | --- | --- |
| `fusion/rules/get` | none | the view below |
| `fusion/rules/set` | exactly one change: `{rule, enabled}`, `{rest}`, `{hourLimit}`, `{longTasks}` or `{wakeWord}`; a rule or preset change may add `expectedRevision` | the view after the change |
| `fusion/rules/recent` | `limit` 1–50 (20), `kind?` `released` or `silenced` | `{day, events: [{id, at, kind, source, tag, sender, channel, action, reason, ruleId?, ruleLabel?, downgraded?}]}`, newest first, today only, no message text |
| `fusion/apps/list` | none | `{apps: [], panels}`: nothing is installed on its own yet |

The view (`haipro.fusion-rules/1`):

```json
{
  "schema": "haipro.fusion-rules/1", "available": true, "revision": 7,
  "rules": [{"id": "boss", "label": "老板 @ 我", "enabled": true, "mode": "wake_agent", "match": "飞书 · 老板"}],
  "rest": {"preset": "context", "defaultMode": "inject_only", "priorityThreshold": "high"},
  "today": {"day": "2026-12-10", "released": 2, "silenced": 37, "ambient": {"released": 1, "silenced": 35}, "notch": {"grown": 1, "silenced": 2}},
  "budget": {"hourLimit": 2, "writable": false, "source": "notch"},
  "longTasks": {"enabled": true, "writable": false, "afterMs": 20000},
  "wakeWord": {"enabled": false, "writable": false}
}
```

- `rules` are the perception hub's own rules (`ambient/config`), in its order. `mode`: `wake_agent` wakes Taku to
  tell the owner in one line, `inject_only` rides along silently with the next turn, `record` only records, `drop`
  mutes. This group switches a rule on or off; it never creates, deletes or edits one. To change what a rule
  matches, use `ambient/config`.
- `rest` is what happens to everything no rule names. Three presets, each exactly a pair of hub settings:
  `silent` = `record` + `urgent`, `context` = `inject_only` + `high` (the default), `wake` = `wake_agent` + `high`.
  Any other pair reads as `custom`; setting a preset replaces it.
- `today`: `released` and `silenced` are totals of two shares. `ambient` is the perception hub's: what woke Taku
  today, and what was recorded, injected silently or muted (not counted: the result of work the owner delegated,
  events from a source that is switched off, merged repeats). `notch` is the notch's: cards and hints that grew into
  text (`grown`) and asks held back as a solid line (`silenced`), as its ledger reports them in the snapshot's
  `budget` section; `null` on a phone without the notch. Counts start again at local midnight and survive a broker
  restart.
- `budget.hourLimit` (0 = no limit) is how many times an hour the notch may grow into text. `source` says whose
  number it is: `notch` = what the notch uses now (Home's policy `fusion.notch.params` → `hourLimit`, as the ledger
  last heard it); `settings` = a user setting kept by a broker group; `default` = the shipped value, on a phone
  without the notch.
- `longTasks`: whether a task that keeps running after the user leaves its conversation goes onto the notch, and
  after how long (`afterMs`).
- `writable`: `fusion/rules/set` can change it. No group keeps the notch's two settings as user settings yet, so
  both are `false` and a change answers `FUSION_SETTING_UNAVAILABLE`; long tasks are always on.
- `wakeWord`: this build has no wake word. It always reads off and cannot be switched on.

## Rules for you

- Change a switch, the preset or the budget only when the user asked for that change. Say what you changed.
- "Who let that through?" → `fusion/rules/recent {kind: "released"}`: each event names its rule (`ruleLabel`) or
  says `reason: "priority_threshold"` (no rule; the preset did it).
- Never answer a needs-you row for the user unless they told you the answer.
- A setting that is not writable is not broken: say that this version cannot change it here. The hourly limit is
  the policy value `fusion.notch.params` → `hourLimit`; `fusion/rules/set` does not write policy tables.

## Errors

`FUSION_ARGUMENT_INVALID` (not exactly one change, a wrong type, an unknown preset, `hourLimit` outside 0–12),
`FUSION_RULE_NOT_FOUND`, `AMBIENT_CONFIG_STALE` (the rules changed since `expectedRevision`: read again),
`AMBIENT_UNAVAILABLE` (no perception hub: `available` is false), `FUSION_SETTING_UNAVAILABLE`, and
`FUSION_GROUP_UNAVAILABLE` until FM-5's broker group is installed.

From the Mac: `haipro fusion rules get | set … | recent | apps` (`flavors/haipro/fusion/cli/rules.py`).
