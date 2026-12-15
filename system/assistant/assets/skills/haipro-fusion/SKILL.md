---
name: haipro-fusion
description: Fusion Mode on the HaiPro phone - read and act on what the notch line, the fleet widget and the in-place surfaces show (Home has no -1 page any more). Use for fusion/* (刘海任务三态, 后台任务进度线, 等你回答的卡片, 侧键就地问答, 就地写回草稿, 选中文字与分享, 收藏, 负一屏四标签, 轮盘, Mac Agent 军团), the shared snapshot fusion/status, and the Home provider methods fusion/state and fusion/act.
---

# HaiPro Fusion

Fusion Mode puts Taku's work beside the app the user is in, without opening the chat: a 2 dp line under the
camera while work runs, a card only when something needs the user, a short lit line when it is done, and a few
surfaces the user calls up themselves (side key, text menu, share sheet, wheel). The contract is
`docs/fusion/README.md`.

Everything the user sees there, the Agent can read and do through the same data:

- `fusion/status` (a broker action, called as `content call --uri content://org.agentos.assistant.open-access
  --method fusion/status --arg '{"afterSeq":0}'`; every `fusion/*` action below is called the same way, with its flat
  fields as the JSON body and no `op`/`action` keys): the one snapshot
  `haipro.fusion-feed/1` that every surface draws from. `{afterSeq, waitMs ≤ 25000}` long-polls for a newer one.
  A snapshot with only `schema`, `seq`, `at` and `boot` means no Fusion group is installed yet.
- `content://org.agentos.agent.home-assistant`, methods `fusion/state` and `fusion/act`: what Home shows right now
  and the actions a user could take on it. `UNAVAILABLE` until a Fusion part is installed.

Until a group's PR is installed on the phone, its actions answer `FUSION_GROUP_UNAVAILABLE`. Say so plainly and
stop; do not retry.

## Groups

Each group documents its actions, fields and error codes in its own reference, written by the PR that ships it:

| Group | Reference | What it covers |
| --- | --- | --- |
| `fusion/task/*`, `fusion/notch/*`, `fusion/ledger/*` | references/notch.md (FM-1) | the notch line, needs-you cards, lit results, the interruption budget |
| `fusion/sidekey/*` | references/ask.md (FM-2) | side-key in-place ask |
| `fusion/field/*`, `fusion/tools/*` | references/field.md (FM-3) | in-place write-back drafts; nothing is ever sent |
| `fusion/saved/*`, `fusion/entry/*` | references/entry.md (FM-4) | text menu, share sheet, saved items |
| `fusion/rules/*`, `fusion/apps/*` | references/page.md (FM-5) | rules, apps and the interruption budget (the -1 page that drew them is gone; the calls remain) |
| `fusion/wheel/*` | references/wheel.md (FM-6A) | the hold wheel |
| `fusion/fleet/*` | references/fleet.md (FM-6B) | the Mac Agent fleet widget and Mac approvals |

## Rules

- Never answer a needs-you card for the user unless they told you what to answer.
- A draft is only proposed; it reaches the other app's field when the user taps Insert, and is never sent.
- Quiet by design: do not turn Fusion into notifications, sounds or pop-ups.
