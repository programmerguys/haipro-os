# Skydive 标注实测

适用于指定的 emulator-5588、LiveOS_RN_Onboard 和合成群聊。复用该测试机的个人 QA 登录与语音连接，设备不使用麦克风。不支持转账、输入、点击、真实聊天或下发 GPT OSS 请求。付费语音服务只在执行 ink_probe.py 时启用。

## 复验

沿用上级文档的 SKY、SC、P、PYTHONPATH。在已安装并校验 chat-source 的空闲测试模拟器 Home 上运行，不能与其他设备验收并行。运行目录不能复用。构建只读固定提交，安装时保留已有 QA 数据。

    cd "$SC"
    SKY_BUILD_OUT="$SC/float-qa/one-tool/sky-current" "$SKY/build.sh" --ink
    "$P" -Bu "$SKY/ink_probe.py" ink-run --install --say '请圈住这几笔花费，在旁边分别标注人均金额。'
    "$P" -B "$SKY/ink/mux.py" float-qa/one-tool/ink-run

也可用 --pcm 取代 --say，参数为合成 int16le 单声道 48 kHz 语音，最多 30 秒。图片默认由主机在专用测试页前台实时采集。--png 可选择同样的群聊截图，须逐像素匹配当前测试屏幕的应用区域。工具仅把原始群聊画面和真实输入音频交给 Skydive；看不到后来叠加的墨迹。命令中的笔迹点和标签文案由远端服务决定，宿主只声明允许的工具。

## 记录与边界

- --ink 仅在构建的测试包内声明悬浮权限。脚本核实 Personal 账号、测试机、前台包和测试包摘要。使用现有本地 ADB bridge。仅在目标窗口保持前台时更新设备端租约，失去前台时停止，降级到未知目标不可用。正常与异常退出均尝试恢复 AppOps、停止受测包并检查转发和服务。运行后仍须看 report.json 中的清理回执。
- 读取 228cd25b 的 SkydiveInkDecoder、SkydiveAgent、SkydiveInkOverlay、InkLabelBackground、ScreenDetail 和 OverlayPalette。只修改临时构建副本，适配窗口、资源和 AndroidX，更新标签样式并追加 dispatchDraw 回执。现有 Accessibility 窗口在专用 QA 包改为不可触摸的 TYPE_APPLICATION_OVERLAY，透明度 0.79，字体走系统 fallback。不启用无障碍，不接手跨设备指针。Skydive 使用 OVERLAY drawing 能力，指令使用原版 LIVE_DRAWING，额外明确仅允许绘制。没有真实语音服务确认的动作不进入面板执行器。
- report.json 中 INK_MAP 给出图像到物理屏幕的尺度，INK_COMMAND 是远端 ready 的绘制字段，INK_APPLIED 是系统解码后的操作，INK_DRAW_FRAME 表示原生 View 已执行一次绘制，可含多个操作。应用和绘制回执都不等于实际可见帧。绝对、相对坐标由原始解码器处理。标签位置可能因边缘、文字密度和前面的标签而移动。画笔使用折线路径，是否构成准确的圆、箭头需逐帧检查。实测静默时间过 2.5 秒且语音已验证才主动结束，不是服务的固有限制。
- 验证静音原片 screen.mp4，使用测试代码目录中的 clock_frames.py 读取两组 Winscope 时钟。mux.py 按最后有声采样对齐 SPEECH_END，保持原速，音轨起点偏差记录在 audit.json，并逐帧对照原始 H264 视频包的内容摘要、PTS 和 DTS。无合规终态时不要把局部画面当作完整成功报告。

## 标注样式与离线回放

ink/overlay.py 在固定提交的临时源码上应用一处文字样式。短标签为白底深字、15sp、单像素细边、4dp 轻阴影和 5dp 直径同色点。多行文字依据实际排版行数改用 17dp 圆角。保留输入原文、同锚点更新、原路径、颜色、橡皮和避让算法。

已有录制的 ink-01、ink-02、ink-03 时，可离线复现。单独的 org.haipro.liveos.inkqa 包只声明悬浮窗权限，无网络、无 auth 入口、无录音权限。独立测试 Activity 仅向系统 DUMP 权限调用方开放。受测模拟器和前台群聊须匹配。构建时先核对原报告哈希，只打包真实墨迹命令和对应群聊截图；测试应用只从私有文件读取三个内置样本名和停止信号，不能传入其他绘图指令。

    cd "$SC"
    SKY_BUILD_OUT="$SC/float-qa/one-tool/sky-style" "$SKY/build.sh" --ink-replay
    "$P" -Bu "$SKY/ink/replay.py" white-run --install

可用 --only ink-01 限定一个样本。脚本核对 APK 哈希、每笔解码数据和 Android 布局回执，结果在 white-run/ink-01.png 和同名 JSONL。额外样本使用相同命名规则。此回放仅验证样式和布局；它使用原始命令的既有顺序，并不保留模型推理间隔或重测速度。多行样式需另有真实换行样本再验收。

    adb -s emulator-5588 shell run-as org.haipro.liveos.inkqa cat files/replay.jsonl

未收到最终绘制回执时，查看 REPLAY_ERROR 中的类型和位置，每次在新的输出目录中重试。先确认已关闭独立回放 Activity 并恢复悬浮窗状态，禁止通过启动语音服务伪造回放。
