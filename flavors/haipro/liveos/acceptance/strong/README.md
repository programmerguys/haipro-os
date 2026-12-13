# 在隔离 AVD 用现有 agy 走主聊天

这是限时开发测试。正式手机的新会话由 `ModelConnection.agyDefault()` 交给 `agy acp`，旧会话依照原归属继续。这里专门覆盖没有安装或登录 agy 的无账号模拟器。不要在用户手机上运行本目录的测试驱动。

## 分工

- Android 的 `AgyAcpChat` 仍接收主聊天请求。仅在非生产队列、单个预先指定的测试会话、root AVD、没有本机 agy、本地写码模型关闭且期限有效时，测试入口才提供替代传输。两端限时最多一小时。
- `agy_session.py` 在 Mac 的空工作目录调用已有登录的 `agy acp`，不向模拟器复制凭据。每次收取一条完整请求前检查一次性 SHA-256。允许发给模型的内容包括该请求、控件定位信息、模型申请读取的测试源码片段及工具结果。禁用客户端工作区和终端能力，拒绝权限请求。只使用不含敏感内容的测试构建。
- 本次桌面 CLI 没有可靠使用会话级 MCP，所以 `PhoneLoop` 在 Android 解析 agy 的结构化指令，使用当前回合授权调用原手机 `live_ui` 并回传实际结果。工具授权不离开设备。读取、生成候选、编译、隔离测试、签名、交付、撤销都走已有手机执行路径。模型决定编辑、断言、发布及撤销。此适配层不在普通 Broker 的 DEX 中。
- 按钮的真实点击、截图、草稿及历史的独立读取由外部 QA 操作。当前适配层没有让模型自己看屏幕。此实验也无法证明生产版 agy 原生 MCP、自主视觉验收或手机离线推理。

## 复验条件和步骤

1. 使用已配置 LiveOS 开发信任、回调测试探针和检查器的独占空白 AVD。核对 user 0、ranchu、Enforcing、无对外路由、非生产队列和原始主聊天绑定。无其他 Broker 在跑。预先用常规 Broker 创建空白测试主聊天，保存原绑定，停止该测试 Broker。不要使用真实主聊天的 ID。
2. 在仓库根目录先运行 `bash system/assistant/build.sh`，再运行 `bash flavors/haipro/liveos/acceptance/strong/build.sh`。后一条输出新目录，内含普通 APK、Broker、独立的 `test.jar` 和摘要。使用相同构建的开发 APK，保持宿主与 kit 匹配。编译测试通过仍需单独检查观测结果。
3. 变量 `SERIAL`、`AVD`、`BUILD`、`AGY`、`CHECKER`、`PROBE` 分别指向已核对的模拟器序列号、AVD 名、新目录、已登录的 CLI 绝对路径、已安装检查器及探针的预期 SHA-256。`THREAD` 仅指上述合成测试会话。`UNTIL` 是本次测试的绝对截止时间，使用 Unix 秒。请预留恢复时间。

```sh
umask 077
RUN=$(mktemp -d "$PWD/out/agy-turn.XXXXXX")
printf '%s' "$THREAD" > "$RUN/main.id"
python3 -I -B flavors/haipro/liveos/acceptance/strong/agy_session.py \
  --serial "$SERIAL" --avd "$AVD" --build "$BUILD" --run "$RUN" \
  --agy "$AGY" --checker "$CHECKER" --probe "$PROBE" --until "$UNTIL"
```

4. 在第二个终端用同一 `RUN`，对审核过的测试文本执行 `printf '%s' "$PROMPT" | shasum -a 256 | cut -d' ' -f1 > "$RUN/allow.sha256"`。在主聊天输入逐字相同的内容并点击发送。每个请求单独授权。不要复制其他会话的上下文。观察 `events.jsonl`。预演未通过时不发布。发布为 `pending` 时不重复发布，以历史和宿主回读为准。
5. 在合成主聊天做真实输入和点击，读 `composer/read`、`liveui/history`、`liveui/list` 以及宿主 `livecap/runtime`。以正常消息请求撤销，再核对当前版本、工作区、草稿、历史及原按钮行为。即使回到相同源码，构建 ID 也应前进。
6. 恢复原主聊天绑定，`touch "$RUN/stop"` 并等进程退出。确认仅本次的转发和 Broker 已停止，按部署记录和哈希清理临时测试 JAR、恢复开发 APK 和检查器。只保留去除会话 ID、授权和账户内容的证据。

[本次实验与证据](../../../../../evidence/live-os/autonomy/agy-hour/README.md)

## 测试适配层的文本边界

只有单独的非空 `answer` 可以成为测试会话的聊天正文。工具请求多出括号、拼接对象或夹带回复时，拒绝执行并返回短提示。不要把模型写的整段 TSX 当作 Markdown 显示。源码里的逻辑或运算符可能触发聊天渲染器的遮罩绘制。

构建普通 Broker 并运行过 `system/assistant/test-agy-acp-host.sh` 后，可从仓库根目录执行离线检查。输出目录仅存放测试类。

```sh
source scripts/android-env.sh
lab=flavors/haipro/liveos/acceptance/strong
dest=$(mktemp -d "$PWD/out/phone-loop-test.XXXXXX")
cp="out/ime-replies-host/json-20240303.jar:system/assistant/out/broker-classes.jar:$ANDROID_JAR"
"$JDK/bin/javac" -encoding UTF-8 -cp "$cp" -d "$dest" "$lab"/{AndroidAcp,PhoneLoop,PhoneLoopTest}.java
"$JDK/bin/java" -cp "$dest:$cp" org.agentos.lab.PhoneLoopTest
```
