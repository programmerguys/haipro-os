---
name: haipro-live-os
description: Live-OS on the HaiPro phone - Taku default visual design for live surfaces (设计规范, Feed, Panel, 组件与界面风格). The whole system UI is live React code the Agent writes (no prefab Feed or Panel) plus a live data bus; change system behaviour while it runs and undo it in one step. Use for 出行/专注/会议/生活模式 (活体副屏 src/livehome/subpages - 主桌面左右一滑的看板, 不动原版图标; 重塑主桌面, 锁屏, 控制中心), livemorph/* (Proactive 场景触发: 航班/专注/早晚间, 秒级推 morph.* 数据 + 原版摄像头挖孔灵动岛, 定时规则, 一键清场), livedata/* (实时数据总线: 航班, 倒计时, 专注, 日程, 天气 秒级刷新), policy/* (系统策略表热下发, 键盘焦点策略), shell/* (SystemUI / Launcher3 温切), hotpatch/* (在手机上直接改界面模块并热更), liveui/* (在手机上直接改任何界面的 TSX 源码 - 桌面, 控制中心, 锁屏与系统工具, 负一屏聊天页, 全套系统 UI - 本机编译签名热切; 个人分支版本管理 - 撤回上一版, 收藏, 切回历史版本, 导出), evolve/* (进化账本 - 提交, 撤销刚才的改动, 回到干净状态), 热重载, 热改系统, 改坏了撤销, 换回昨天那套.
---

# HaiPro Live-OS

## Default appearance for live surfaces

For every visible change use the [Taku design defaults](references/design.md) before writing the UI.
Honor the owner's chosen style and the existing surface. Use the [visual review](references/design-review.md)
before delivery and check the actual render afterwards. This includes new desktop pages, Feed, Panels,
lock screen, system tools and user-authorized proactive changes. Feed surfaces what is relevant now. A pinned Panel keeps a workspace available. They may have
different code, views and gestures over a shared object. See the [continuity checks](references/design-review.md).
These defaults supply no business data,
component schema, permission or reason to change an interface the owner did not ask to change.

**The Living OS supports Feed and Panels through hot-reloadable source.** Every live surface (the main desktop, the lock
canvas, the pull-down control center, the four system tools and the -1 chat page)
is React code under `src/` that you write and hot-cut with `liveui/*`. Read current facts from the authoritative
native API, durable state or the live data bus (`livedata/*`). Use code for new UI and behavior. Do not inject
a generic card layout as data. The Dynamic Island around the camera cutout is not one of them: it is SystemUI's
native island (`system/island`), which shows ongoing `taku.island.v2` notifications that apps (Taku's conversation,
Fusion, dining) post; never draw a second island in a live surface.

Change the phone's own behaviour while it runs. Every lane rolls itself back when the change breaks something it can
detect (a crash, no first frame within 1.5 s, a probe that fails). It cannot detect "works but looks wrong": for that,
undo.

For an existing action on a known object, check [livecap](references/livecap.md). When the request
calls for new behavior, inspect the real target and write the required code. Do not redirect the owner
to a configuration editor. Read `liveui/status` and [check the installed base](references/liveui.md#prepare-the-installed-base)
before changing source. On a provisioned development host the Agent can run `liveui/bootstrap` once
to prepare the phone's own compiler and versioned source. Preview, bind the checked plan on apply,
then verify the actual feature from its usual entry point. A commit alone cannot establish success.

## Editing source in the current chat

When available, prefer the [native `taku_phone.live_ui` tool](references/liveui.md#turn-bound-proposals)
for source changes explicitly requested by the owner. Inspect with `status`, `search` and `slice`,
then privately compile your edits with `preview`. Check the changed scope and test coverage.
Publish only the approved digest from that turn. For an explicit undo, read `history` and use the current revision and build as preconditions for `undo`. Do not use the shell to work around a
refusal, failed test, concurrent edit or cancelled turn.

## How to call

Every action in this skill (`livecap/*`, `livemorph/*`, `livedata/*`, `liveui/*`, `evolve/*`, `hotpatch/*`, `policy/*`, `shell/*`) is one `content call` on the
Assistant's open-access provider, run in your shell on the phone. For this shell interface the method is the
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
| A state that lasts **more than 15 minutes** and the phone should wear it: a trip (出行: 航班, 接送, 酒店), focus (专注, 番茄钟), a meeting or presentation, sleep / workout / cooking (生活模式), or a Proactive context (a `[感知·livemorph]` event) | **The standard scene loop** below: a live subpage beside the desktop + `livemorph/trigger`, then say in one line what changed and how to go back. |
| "把主桌面整个换成…", "重新设计我的桌面" (the desktop itself) | Only then edit `src/livehome/LiveHomeRoot.tsx` and its parts. |
| A fact that moves inside a surface you already wrote: the gate changed, the next meeting, the countdown target | **Only `livedata/set`.** No code, no apply. |
| "改歪了 / 撤回 / 换回原来那套" | Undo (below). |

The standard scene loop (出行 / 专注 / 会议 / 生活, or a Proactive context):

1. **Data first.** Put the facts on the bus with `livedata/set` (one topic per thing: `trip.flight`, `focus.session`,
   `meeting.next`). See [references/livedata.md](references/livedata.md).
2. **A live subpage, not a new desktop.** Write the board as a **new file in `src/livehome/subpages/`** and register
   it in `src/livehome/subpages/registry.ts` (see "Live subpages" in [references/liveui.md](references/liveui.md)):
   the owner swipes left or right from their desktop to reach it, and their icon pages stay exactly as they are.
   Design within `src/liveshell/designTokens.ts` (`themeFor(background)`, `type`, `space`, `radius`, `safeArea`) and
   read the bus with `useLiveData('<topic>', fallback)`. Touch `LiveHomeRoot.tsx` only when the owner asks for the
   desktop itself to change (a dark desktop must then call `home.setStatusBarStyle(themeFor('black').statusBar)`).
3. **`liveui/apply`** with a summary the owner would say ("出行：NH968 航班副屏"), then **`liveui/tag`** it
   (`"出行·东京 12-14"`), so it can come back by name. The lock canvas (`src/liveapps/LiveLockCanvasRoot.tsx`) can show
   the same topics.
4. **`livemorph/trigger`** the scene (`morph.*` on the bus + SystemUI's camera-cutout island). See
   [references/livemorph.md](references/livemorph.md).

When the scene ends (the flight landed, focus finished, the owner says "结束了"): remove the board (its registry entry
and its file, then `liveui/apply`; or `liveui/undo` / `liveui/checkout` the earlier tag), then
**`livemorph/clear`** with the scene's topics (clears `morph.*`, takes the island down). Tell the owner in one line.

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
| `livemorph/*` | [references/livemorph.md](references/livemorph.md) | Proactive scenes: `morph.*` live data, SystemUI's camera-cutout island and an Agent signal in one call; morning/evening rules (off by default); one-call clear |
| `livedata/*` | [references/livedata.md](references/livedata.md) | the live data bus: the values every live surface shows (flight, countdown, focus, agenda, weather, the feed's cards), updated in about a second with no compile |
| `liveui/*` | [references/liveui.md](references/liveui.md) | any screen of the phone's UI from its TypeScript source (`src/`: desktop, control center, lock canvas and system tools, the -1 page and chat, every component), compiled, signed and hot-cut on the phone; every version kept on the owner's personal branch (undo, checkout, tag, export) |
| `evolve/*` | [references/evolve.md](references/evolve.md) | the ledger over all of the above: commit, log, undo, checkout, clean |
