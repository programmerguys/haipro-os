# HaiPro OS 原生 MDX

MDX 编译器是构建工具，依赖单独锁定。启动前在 system/agent-app 运行 npm ci --ignore-scripts --prefix scripts/mdx。编译器用 @mdx-js/mdx 解析源码，将 Markdown 语义映射到 LiveKit 与 React Native，并保留原生 JSX、表达式、模块导入和顶层导出。程序交给原有的 TS 检查、构建、签名和热更新流程。编译过程不运行用户代码，也不包含 WebView。

单份文件可通过标准输入编译。--check 在内存里把文档放到实际模块路径，同时检查对应原生根和类型。成功时标准输出为 TSX，失败时返回非零值和短错误码。--worker 用于生成时的常驻解析，类型检查由常驻桌面发布器承担。

    node scripts/live-mdx.mjs home --check < my-home.mdx
    node scripts/live-mdx.mjs controls --check < my-controls.mdx

| 目标 | 生成的内容 | 绑定 |
| --- | --- | --- |
| home | 整张主屏 | livehome/GeneratedDesktop，跟随设置版本提交 |
| onboarding | 每一屏开机引导 | liveonboard/Generated，保留原有宿主的设置事务 |
| controls | 控制中心与通知区域 | livemdx/Controls |
| lock | 锁屏可视层 | livemdx/Lock，系统保留原生解锁与认证 |
| application | 系统工具入口及工具内容 | livemdx/SysApps |
| assistant | 会话主屏 | livemdx/Chat |
| minusone | 负一屏 | livemdx/MinusOne |

各入口独立。后五项没有加载个人程序时使用原界面，统一契约见 src/livemdx/contract.ts。Home 由编译器声明 ownsCanvas，宿主提供真实图标、壁纸和操作，桌面是否包含入口以及怎样布局都来自文档。只在用户明确要求某一项能力且宿主确有该操作时调用它。交互后的状态以设备为准。MDX 负责可见交互，驱动、认证、权限和系统服务仍在 Android 运行。

GPT OSS 生成入口位于 system/assistant/tests 下。live-onboard-avd/flow.py 生成首启与个性化桌面，live-voice-edit/os_mdx.py 生成其他五个目标。传入已授权的模型连接和任务，返回通过检查的 MDX、TSX 及脱敏轮次记录，不默认写入共享入口。live-skydive-avd/journey.py --mdx 验证一份可操作的主屏和另一次局部补全。第二次生成结束时，只允许替换第一份 MDX 自选的标记范围。
