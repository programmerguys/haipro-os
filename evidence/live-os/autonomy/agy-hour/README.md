# 2026-12-13 · agy 在主聊天改写现有交互并撤销

隔离 Android 模拟器，Taku Agent 开发宿主，测试用主聊天，同一 agy 会话。模型由 Mac 已登录的 Antigravity CLI 1.5.30 提供，ACP 返回 `gemini-4-neon-high`。模拟器调用手机端工具，测试人员独立操作界面。未使用小模型、手写业务补丁、专用页面或配置面板。未通过 Pixel 9、G4、正式盲测或手机独立推理验收。

## 事实与证据

| 主聊天回合 | 观察到的结果 | 记录 |
| --- | --- | --- |
| 1 · 打码 | 首次隔离测试依赖不全，同回合修改锁定断言被拒，没有交付 | [工具回执](receipts.json) |
| 2 · 要求自己补齐测试依赖 | 预演通过，r2 热切换到 hp-4-ac69bb。点击后 123456789 成为 *****6789，12 不变，可继续编辑，空草稿不弹菜单 | [实际代码](published-diff.json) · [交互](interact.json) · [追测](more.json) |
| 3 · 撤销 | agy 先核对版本，仅撤销 r2。hp-5-base 恢复附件菜单和原始源码。未赶上在此次切换前放入非空草稿 | [撤销后再次点击](restore.json) |
| 4 · 排序去重 | 仅一条自然语言需求。r3 初始 pending，输入忙时推迟。收起键盘后 hp-6-6e992e 生效，草稿不变，点击后才整理为 apple, lime, pear | [实际代码](sorted-diff.json) · [切换前](sort-sentinel.json) · [切换后与点击](sort-result.json) |
| 5 · 撤销 | agy 确认 r3 后回退到 factory。新构建 hp-7-base。Keep draft 731590 逐字保留，四项菜单恢复。撤销前主动收起键盘，撤销后输入框未聚焦 | [切换前](undo-sort-sentinel.json) · [切换后与点击](undo-result.json) |

[完整合成对话](all-messages.json)可与[请求摘要、模型和工具回执](receipts.json)逐条对照。第 1 至 3 条由测试端将中文写入同一草稿并重新打开开发应用，再点击实际发送键。第 4 至 5 条通过 Android 输入事件直接输入和发送，进程 14193 在两次切换间保持一致。第 4 回合结束时模型如实报告等待生效。此后测试端确认界面生效，第 5 回合的第一次历史读取也确认了 r3。代码生成、隔离测试及版本操作由 agy 驱动，界面验收独立执行。

[宿主原始日志节选](hot-cuts.txt)中四次成功切换的 frameMs 分别为 276、256、237、253。该计时从实际进入切换开始，未含推理、测试和等待。排序需求由 ACP 接收至首帧日志约 95 秒，其中首次 [BUSY_INPUT](postponed.txt) 至成功切换约 37.6 秒。仅用于定位延迟。没有测量完整输入至可交互分布、物理屏幕呈现或加速倍数。焦点、组合输入、重启和自动故障回滚未作完整验收。

## 核验

在本提交根目录运行 `python3 -B evidence/live-os/autonomy/agy-hour/verify.py`，读取源码并复算两个实际修改哈希，检查消息摘要、预演与发布摘要、历史、草稿和恢复。它核对归档材料，无法替代重新操作设备。原始截图仅保留在本地 `screenshots/agy-hour` 并以[摘要](screens.json)索引。

[测试适配层与运行条件](../../../../flavors/haipro/liveos/acceptance/strong/README.md) · [实测构建](build.json) · [环境恢复](cleanup.json) · [回归记录](tests.txt)。初次直接 MCP 探索未成功，后续采用独立测试 DEX 转接结构化调用。更早一次适配尝试在搜索阶段耗尽调用额度。这里归档最终适配版本的全部五条请求，包含未发布的那条。
