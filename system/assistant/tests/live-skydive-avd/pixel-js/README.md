# Pixel 独立 RN 验证包

此目录只负责桌面源码的离线打包与校验。主机通过同级 pixel-host 运行生成的 bundle。这里没有设备命令、语音传输或在线模型调用。

## 构建

在本目录运行。使用同一 worktree 的 system/agent-app 所安装的 React Native 0.88.1、Metro 和 TypeScript。标准 JS 发布包可交给 Hermes。

```sh
node build.cjs
node verify.cjs
```

默认构建五个输入。路径以个人工作目录内的 haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop 为准。

| 文件 | 输入 |
|---|---|
| blank.js | 同级测试目录的 empty.tsx.inc |
| 01.js、02.js、03.js | pomo-09 对应编号目录的 ready.tsx |
| 04.js | pomo-09-reviewed/ready.tsx |

加入其他输入时，用独立名称即可。生成目录固定为上述目录下的 pixel-qa/js-build。每个产物附同名 .json，含源码和 bundle 的 SHA-256 以及字节数。输出到目标之前先通过原有应用的桌面检查器。核对 JS 语法、发布标识、桥接名称、原始 TSX 哈希和入口类型后再交给设备。

```sh
node build.cjs candidate=/absolute/path/to/ready.tsx
node verify.cjs candidate
```

## 宿主边界

- LiveStage 使用 NativeModules.StageStore 的同步 read()、write(string) 和 ready()。只有持久化成功才设置 React 状态，双 requestAnimationFrame 回调一次 ready()。画面还要通过设备截图与录屏判断。
- 原样复制每个待测源文件和原版 LiveKit 基础实现。项目的平面控件、字号、色板、时间格式、动画偏好等来自原源文件。使用 Intl 提供 locale，避免引入 Expo 原生服务。这个精简入口没有图标/原生 SVG 等扩展，也不支持应用启动和应用列表。
- 宿主提供独立状态域，顶部和底部保留 48dp 和 40dp。主机测试完成后由操作方清理验证应用。默认构建结果只能证明这些已生成 TSX 能打包。真机热切、语音生成和用户触控都需要分别验收。
