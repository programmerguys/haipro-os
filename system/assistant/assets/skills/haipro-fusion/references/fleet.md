# Mac Agent fleet and Mac approvals (`fusion/fleet/*`, FM-6B)

The owner's Macs that take delegated work show on one home-screen widget: one row per machine (online dot, name,
the agents on it, how many runs are open there), "N 件等你" in its title when something waits for the owner, and the
latest finished run on the last line. Tapping it opens Taku, the standalone Agent app (Home has no -1 page any more). A Mac can also
stop a run to ask the owner first (an "ask" runner): the question reaches the phone, and the owner's answer goes
back to the Mac.

## Read

`fusion/status` (the shared snapshot) carries the widget's data as `fleet`:

```json
{"ready": true,
 "nodes": [{"id": "mac-mini", "label": "Mac mini", "online": true, "agents": ["Claude", "Codex"], "running": 2, "needs": 1},
           {"id": "phone", "label": "Phone", "online": true, "agents": ["Taku"], "running": 1, "needs": 0}],
 "latest": {"title": "修好 PR #148 的 3 个测试", "endedAt": 1765339320000}}
```

- Machines come in the node config's order (only those that take `delegate.start`), then this phone (`id: "phone"`,
  the widget writes "本机"). Nothing is invented: an idle machine has `running: 0`, no Mac configured means only the
  phone's row, and `ready: false`.
- `online` is what the phone last heard: a background pull (`pollSeconds`) in the last three periods (≥ 3 min) decides
  it; without one, a live Connect session or contact about a run in the last 5 min. A Mac without background pulls
  and without a recent run reads offline.
- `agents`: the providers the Mac last reported ready (`delegate/capabilities`), else the ones seen running there.
- `needs`: open runs on that machine that wait for the owner. `latest`: the newest completed run within a day.

`fusion/fleet/status` (no arguments) returns `{fleet, asks, handoff: {ready, defaultNode}}`. Each entry of `asks`:

```json
{"askId": "q-19a0…", "taskId": "dg_…", "nodeId": "mac-mini", "nodeLabel": "Mac mini", "title": "Push fix", "provider": "claude",
 "kind": "permission", "text": "Push the fix to PR #148?", "detail": "{\"command\":\"git push\"}", "answerable": true,
 "options": [{"id": "yes", "kind": "allow", "label": "Allow"}, {"id": "no", "kind": "reject", "label": "Reject"}],
 "askedAt": 1765339012000, "sentAt": 1765339011400, "expiresAt": 1765339672000}
```

- `text` is the Mac's own words (clipped, never rewritten). Quote it as it is. `askedAt` is when the phone heard
  it, `sentAt` the Mac's own clock when it asked (only for measuring delivery time).
- `kind: "t3"` is a T3 thread waiting for an answer inside T3: `answerable: false`, no options. Tell the owner to
  answer it in T3; it cannot be answered from the phone.
- A `permission` ask waits on the Mac at most its `timeoutMs` (10 minutes by default), then the Mac answers it as
  "reject" and the ask disappears here (`expiresAt` is that time plus a minute).

Home's widget itself: `content://org.agentos.agent.home-assistant` method `fusion/state` → `fleet`:
`{enabled, placed, drawnAt, drawn, error, model, open}` (`placed` = widgets on the home screen; `model` = what they
draw). `fusion/act {"part": "fleet", "op": "refresh"}` redraws them now.

## Act

- **Answer a Mac's question**: `fusion/task/answer` with the delegated task (FM-1's notch group), which calls the
  `delegate.answer` hook with `{taskId: "dg_…", askId, optionId}`. Only when the owner told you what to answer. Errors:
  `DELEGATE_ASK_GONE[:ASK_EXPIRED|ASK_ENDED|ASK_NOT_FOUND]` (it timed out or the run moved on: say so, nothing was
  approved), `DELEGATE_ASK_NOT_ANSWERABLE` (T3), `DELEGATE_OPTION_INVALID`, `FUSION_ANSWER_UNSUPPORTED` (that Mac's
  bridge or its node config does not take `delegate.answer`), `REMOTE_NODE_UNREACHABLE` / `CONNECT_*` (the Mac is
  away; the question stays, try again later). Answering twice returns the first answer with `duplicate: true`.
  A late or missing answer is never consent: the Mac rejects on timeout.
- **Hand work to a Mac**: `fusion/fleet/handoff {prompt, attachments?, nodeId?, title?}` = one `delegate/start` on
  the default (or named) Mac that wakes the main chat when it ends. `attachments` (≤ 8): `{kind: "link", url,
  title?}`, `{kind: "text", text, title?}` or `{kind: "file", name, title?}` (a Mac cannot open the phone's files: a
  file goes by name). The title defaults to the prompt's first line. Errors: `FUSION_ARGUMENT_INVALID`,
  `DELEGATE_NO_NODE`, `DELEGATE_UNAVAILABLE`, and `delegate/start`'s own.
- **Open what a widget tap opens**: `am start -n org.agentos.agent/org.agentos.agent.home.HomeActivity -a
  org.agentos.agent.home.fusion.fleet.OPEN --ez org.agentos.agent.home.fusion.fleet.OPEN_STRIP true`.
- **Put the widget on the home screen**: the owner's choice; with their go-ahead, through `HomeLayoutProvider`
  (`content://org.agentos.agent.home-layout`). The widget is only offered once a Mac is configured.

## Turning a Mac's asking on

Off by default: a runner answers ACP permission requests by its config (`acpPermission: "reject"` or `"allow"`).
`"ask"` on a runner in the Mac's runners file (and `delegate.answer` in both the bridge's `--tasks` and the phone's
node config for that Mac) makes that runner stop and ask the phone. It is a behaviour change on the Mac (its turn
waits up to 10 minutes); change it only when the owner asks. See `flavors/haipro/bridge/README.md`, section 1e.
