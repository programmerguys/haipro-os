---
name: haipro-live-os
description: Live-OS on the HaiPro phone - change system behaviour while it runs and undo it in one step. Use for policy/* (系统策略表热下发, 键盘焦点策略), shell/* (SystemUI / Launcher3 温切), hotpatch/* (在手机上直接改界面模块并热更), liveui/* (在手机上改桌面/系统应用的 TSX 源码, 本机编译签名热切), evolve/* (进化账本 - 提交, 撤销刚才的改动, 回到干净状态), 热重载, 热改系统, 改坏了撤销.
---

# HaiPro Live-OS

Change the phone's own behaviour while it runs, through the `haipro` native op (`taku_phone.native` with
`op: "haipro"`). Every lane rolls itself back when the change breaks something it can detect (a crash, no first
frame within 3 s, a probe that fails). It cannot detect "works but looks wrong": for that, undo.

Until a family's PR is installed on the phone, its actions answer `LIVE_FAMILY_UNAVAILABLE`. Say so plainly and
stop; do not retry.

## Undo first

- "撤销刚才的改动" / "undo that" → `evolve/undo`.
- "全部恢复" / "back to clean" → `evolve/clean`.

## Families

Each family documents its actions, fields and error codes in its own reference, written by the PR that ships it:

| Family | Reference | What it changes |
| --- | --- | --- |
| `policy/*` | [references/policy.md](references/policy.md) | policy tables in the agent, SystemUI, Launcher3 and system_server, applied in milliseconds |
| `shell/*` | [references/shell.md](references/shell.md) | a SystemUI or Launcher3 APK, swapped with one process restart |
| `hotpatch/*` | [references/hotpatch.md](references/hotpatch.md) | TakuAgent UI modules, linked and signed on the phone |
| `liveui/*` | [references/liveui.md](references/liveui.md) | the live desktop, system apps and control center from their TypeScript source, compiled, signed and hot-cut on the phone |
| `evolve/*` | [references/evolve.md](references/evolve.md) | the ledger over all of the above: commit, log, undo, checkout, clean |
