---
name: haipro-live-os
description: Live-OS on the HaiPro phone - the whole system UI is live React code the Agent writes (no prefab Feed or Panel) plus a live data bus; change system behaviour while it runs and undo it in one step. Use for 出行/专注/会议/生活模式 (重塑主桌面, 锁屏, 控制中心), livedata/* (实时数据总线: 航班, 倒计时, 专注, 日程, 天气 秒级刷新), policy/* (系统策略表热下发, 键盘焦点策略), shell/* (SystemUI / Launcher3 温切), hotpatch/* (在手机上直接改界面模块并热更), liveui/* (在手机上直接改任何界面的 TSX 源码 - 桌面, 控制中心, 锁屏与系统工具, 负一屏聊天页, 全套系统 UI - 本机编译签名热切; 个人分支版本管理 - 撤回上一版, 收藏, 切回历史版本, 导出), evolve/* (进化账本 - 提交, 撤销刚才的改动, 回到干净状态), 热重载, 热改系统, 改坏了撤销, 换回昨天那套.
---

# HaiPro Live-OS

**The Living OS: there is no prefab Feed and no Panel any more.** Every live surface (the main desktop, the lock
canvas, the pull-down control center, the four system tools and the -1 chat page)
is React code under `src/` that you write and hot-cut with `liveui/*`, and every number those surfaces show comes from
the live data bus (`livedata/*`). Code changes rarely; data changes every second. Never reach for a card template:
write the surface, then feed it. The Dynamic Island around the camera cutout is not one of them: it is SystemUI's
native island (`system/island`), which shows ongoing `taku.island.v2` notifications that apps (Taku's conversation,
Fusion, dining) post; never draw a second island in a live surface.

Change the phone's own behaviour while it runs. Every lane rolls itself back when the change breaks something it can
detect (a crash, no first frame within 3 s, a probe that fails). It cannot detect "works but looks wrong": for that,
undo.

## How to call

Every action in this skill (`livedata/*`, `liveui/*`, `evolve/*`, `hotpatch/*`, `policy/*`, `shell/*`) is one `content call` on the
Assistant's open-access provider, run in your shell on the phone. There is no separate tool for it. The method is the
action name, and `--arg` is the flat JSON body of the action. Do not put `op` or `action` in the body; those keys are
refused with `UNSUPPORTED_PARAMETER`.

```sh
D=content://org.agentos.assistant.open-access
hp() {  # hp <family/action> ['<json body>']
    if [ "$#" -ge 2 ]; then content call --uri "$D" --method "$1" --arg "$2"; else content call --uri "$D" --method "$1"; fi
}
hp evolve/status
hp evolve/undo
hp evolve/undo '{"n":3}'
```

The answer is printed as `Result: Bundle[{result=<json>}]`:

- `{"ok":true,"result":{…}}`: success. `result` is the action's answer described in its reference.
- `{"ok":false,"code":"…"}`: failure. `code` is one of the action's error codes (`LIVE_UI_WRITE_CONFLICT`, …), or a
  provider-level code such as `INVALID_ARGUMENT` (the body is not JSON) or `PERMISSION_DENIED`.
- `{"ok":true,"resultUri":"content://…/result/<token>"}`: the answer was over 256 KB. Run
  `content read --uri <resultUri>` once, within 30 s, from the same shell.

For a body that holds file contents, do not quote it by hand. Write the JSON to a file with your file tool and pass
it with `--arg "$(cat req.json)"` (see [references/liveui.md](references/liveui.md)). One shell argument holds at most
about 128 KB; for a larger file, split it into smaller modules.

These families answer only the phone's own Agent (root, system or shell) and trusted platform components. An
ordinary app gets `PERMISSION_DENIED` with `reason: TRUSTED_CALLER_ONLY`, even if the owner has granted it
`taku.root`. If a method answers `UNKNOWN_METHOD`, the Assistant on this phone predates generic forwarding.
Say so and stop.

Until a family's PR is installed on the phone, its actions answer `LIVE_FAMILY_UNAVAILABLE`. Say so plainly and
stop; do not retry.

## Route the request first (自动意图分流)

Decide before you touch anything:

| The owner asks for… | Do |
| --- | --- |
| A one-off answer or a short result: "东京现在几点", "帮我算一下", "这周天气怎么样", "NH968 准点吗" | **Reply in the chat.** Nothing on the system changes. |
| A state that lasts **more than 15 minutes** and the phone should wear it: a trip (出行: 航班, 接送, 酒店), focus (专注, 番茄钟), a meeting or presentation, sleep / workout / cooking (生活模式) | **Reshape the shell** with the four steps below, then say in one line what changed and how to go back. |
| A fact that moves inside a surface you already wrote: the gate changed, the next meeting, the countdown target | **Only `livedata/set`.** No code, no apply. |
| "改歪了 / 撤回 / 换回原来那套" | Undo (below). |

Reshaping the shell for a mode (出行 / 专注 / 会议 / 生活):

1. **Data first.** Put the facts on the bus with `livedata/set` (one topic per thing: `trip.flight`, `focus.session`,
   `meeting.next`). See [references/livedata.md](references/livedata.md).
2. **Design within the tokens.** Write the surfaces with `src/liveshell/designTokens.ts` (`surface`, `text`, `type`,
   `space`, `radius`, `safeArea`; `themeFor(background)` gives the colours *and* the status bar style), reading the
   bus with `useLiveData('<topic>', fallback)` from `src/liveshell/useLiveData.ts`. A dark desktop must call
   `home.setStatusBarStyle(themeFor('black').statusBar)` or the clock and signal icons disappear.
3. **`liveui/write` + `liveui/apply`** with a summary the owner would say ("出行模式：黑底航班倒计时").
   Usually: `src/livehome/LiveHomeRoot.tsx` (desktop), `src/liveapps/LiveLockCanvasRoot.tsx` (lock canvas).
4. **`liveui/tag`** the result on the owner's personal branch (`"出行·东京 12-14"`), so it can come back by name.

When the mode ends (the flight landed, focus finished, the owner says "结束了"), clear its topics
(`livedata/clear`) and go back: `liveui/checkout` the tag the owner used before (see `liveui/history`), or
`liveui/undo` if the mode was the last change. Tell the owner in one line.

## Undo first

- A change you made with `liveui/*` (any screen's source) and the owner says "改歪了 / 撤回上一版 / undo that" →
  `liveui/undo`. "切回昨晚那套极简黑金" → `liveui/checkout` with that tag (`liveui/history` lists versions and tags).
  "恢复出厂界面" → `liveui/revert`. See [references/liveui.md](references/liveui.md).
- Any other change (or you do not know which lane made it) → `evolve/undo`.
- "全部恢复" / "back to clean" → `evolve/clean`.

## Families

Each family documents its actions, fields and error codes in its own reference, written by the PR that ships it:

| Family | Reference | What it changes |
| --- | --- | --- |
| `policy/*` | [references/policy.md](references/policy.md) | policy tables in the agent, SystemUI, Launcher3 and system_server, applied in milliseconds |
| `shell/*` | [references/shell.md](references/shell.md) | a SystemUI or Launcher3 APK, swapped with one process restart |
| `hotpatch/*` | [references/hotpatch.md](references/hotpatch.md) | TakuAgent UI modules, linked and signed on the phone |
| `livedata/*` | [references/livedata.md](references/livedata.md) | the live data bus: the values every live surface shows (flight, countdown, focus, agenda, weather, the feed's cards), updated in about a second with no compile |
| `liveui/*` | [references/liveui.md](references/liveui.md) | any screen of the phone's UI from its TypeScript source (`src/`: desktop, control center, lock canvas and system tools, the -1 page and chat, every component), compiled, signed and hot-cut on the phone; every version kept on the owner's personal branch (undo, checkout, tag, export) |
| `evolve/*` | [references/evolve.md](references/evolve.md) | the ledger over all of the above: commit, log, undo, checkout, clean |
