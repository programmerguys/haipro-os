# Pixel 9 独立 LiveStage 宿主

仅用于受控本地 QA。这个 debuggable APK 的 applicationId 为 `org.haipro.liveos.stagehost`，不注册 HOME、系统服务、麦克风、屏幕捕获或网络权限。Gradle 离线构建复用本机 SDK 36、JDK 17、React Native 0.88.1 和 Hermes 260318099.0.5，使用 Android 本地调试签名。

执行 `./build.sh`，脚本会先用 NDK 28 编译 `src/main/jni/OnLoad.cpp`，将 React Native 的 `FBReactNativeSpec_ModuleProvider` 注册给 TurboModule 管理器。缺少此库时应用仍能编译，但 `PlatformConstants` 等核心模块无法在真机加载。生成 APK 后执行 `./verify-package.sh`，可离线核验签名、16 KB 对齐、包名、依赖、字体和权限。输出至 `~/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/pixel-qa/host-build/stagehost.apk`。应用必须通过自己的私有目录接收经过检查的完整 Metro release bundle，没有内置业务组件。JS 入口需为 `AppRegistry.registerComponent('LiveStage', …)`，主程序根组件通过 `NativeModules.StageStore` 使用同步方法。

- `read()` 读取本应用私有 JSON 对象字符串，初始为 `{}`。
- `write(json)` 接受序列化 JSON 对象，原子保存成功后返回 true。跨热重载使用相同的数据键、含义和时间单位。
- `ready()` 在双 requestAnimationFrame 后调用。它代表 JS 报告本次挂载，不代替实际录屏验证。

主机驱动只对明确选定的测试机通过 `run-as org.haipro.liveos.stagehost` 操作本包的 `files/`。先将 bundle 写到临时文件并原子改名为 `files/index.android.bundle`，再将其小写 SHA-256 十六进制摘要和可选的空格加 `reset` 写到临时文件并原子改名为 `files/ready`。首次启动前预置空白版本，在一次全新测试开始时才使用 reset 来重置本包私有的 QA 状态。校验摘要用于防止半包和意外错包，只允许受信本地驱动提交文件。

启动活动 `.MainActivity` 后按顺序等待 `files/visible` 与本次摘要一致（排除换行），才提交下一份完整代码。应用在本机内存里保留切换前自己的画面，收到 JS 的 ready 回调后清除。每次成功通过 `LiveStage` 日志标签报告摘要前缀，失败写入 `files/error` 的固定错误类别。应用只在前台运行时保持亮屏，测试结束退出并清理本 QA 安装。整个过程不需要 root、修改用户桌面或访问其他包数据。
