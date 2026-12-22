# LiveOS 单文件编辑

每个任务在一个私有目录里维护一个 TSX 模块。模型只接触当前任务的输入和该文件的内容。系统负责选择路径、类型检查、签名、发布与回滚。模型不能运行命令或指定别的文件。

- 新建时先写完整源码。修改时提供 `existing` 和 `request`，第一轮直接生成补丁。失败时调用方保留原文件。
- 一次任务共享 20 秒生成和检查预算，最多 3 次模型调用，首稿计入。签名和设备发布另计。传输失败不自动重发。无变化、重复的同一错误、任务失效或超时都提前结束。
- 补丁相对同一版本一次应用，必须唯一定位且不相交。编译器能指出行或 JSX 元素时提供短编号。原文不匹配只允许一次带编号的消歧，仍计入调用上限。源码没变就不重复检查。拒绝整文件替换。
- 每次变更只提交一份候选给常驻检查器。确定性的 RN 语法转换仍需重新检查。只有通过检查的程序才会返回给发布者。调用方可传 `review` 回调，在首个合格稿上返回一个简短的实际问题或空值。默认不发起额外审美评审。修订失败返回上一个已通过版本，任务已过期则连这个版本也丢弃。
- `Result.rounds` 只记录动作、时间、受影响行数和错误分类。不要把源码、屏幕内容、请求正文、模型输出或凭据写进遥测。原始 TSX 和媒体不应作为跨任务上下文。

## 在首次开机工作树使用

运行入口为同一 checkout 的 `../live-onboard-avd/flow.py`。选择 `LIVEOS_UI_MODEL=gpt-oss-120b` 时，启动器通过继承的只读管道传入一行个人试用密钥，`LIVEOS_CEREBRAS_KEY_FD` 仅为管道描述符编号。不读取手机登录态，密钥不放在启动参数里。调用方也可直接用 `flow.edit_session('gpt-oss-120b', fd)` 在同一上下文内复用预检服务。未选择此后端时沿用设备 agy。

`editor.run(event, work=staging_dir, is_current=is_current, existing=tsx, request=instruction)` 返回一个 Result。新建页面省略后两个参数。`is_current` 必须检查当前任务的版本。收到 `source=None` 时不要用失败草稿覆盖已发布程序。GPT-OSS 路径只发送该轮输入的文本信息和相关的同一份代码，不向模型发送截图、应用清单或媒体；已有模块含内嵌图片时拒绝远程编辑。没有启用照片搜索。

## 回归

- 在本目录运行 `python3 -B -m unittest test_ui_agent test_patch`。
- 在首次开机工作树的 `system/agent-app` 运行 `node --test scripts/live-feedback.test.mjs scripts/live-check-worker.test.cjs scripts/onboard-check.test.mjs`。
- 在该工作树的 `system/assistant/tests/live-onboard-avd` 运行 `python3 -B -m unittest test_flow test_desktop`。

这些回归不调用付费模型，不触碰设备。视觉质量和点击行为另用隔离模拟器核实。
