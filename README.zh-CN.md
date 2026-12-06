<h1 align="center">Taku OS</h1>

<p align="center"><img src="docs/media/taku-os-banner.webp" alt="Taku OS — 每个时代都需要自己的操作系统" width="100%"></p>

<p align="center"><strong>面向 AI 时代的开源手机操作系统。</strong></p>

<p align="center">AI 是手机系统的一部分。设备端 Agent 可以跨支持的应用执行任务、按需生成新应用、调用相机和传感器，并在明确的权限边界内使用后台工作区。</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue.svg" alt="License: Apache-2.0"></a>
  <a href="https://github.com/Taku-OS/taku-os/releases/latest"><img src="https://img.shields.io/github/v/release/Taku-OS/taku-os?label=Latest%20Release" alt="Latest Release"></a>
  <a href="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml"><img src="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://discord.gg/NYK47Ngucm"><img src="https://img.shields.io/badge/Discord-Join%20Community-5865F2?logo=discord&logoColor=white" alt="Discord"></a>
  <a href="https://trendshift.io/repositories/374755"><img src="https://img.shields.io/badge/Trendshift-Trending-orange" alt="Trendshift"></a>
</p>

<p align="center"><a href="#开始使用">开始使用</a> · <a href="https://docs.taku.ai/zh/os/">文档</a> · <a href="https://github.com/Taku-OS/taku-os/releases">发布版本</a> · <a href="https://taku.ai">官网</a> · <a href="https://discord.gg/NYK47Ngucm">Discord</a> · <a href="LICENSE">许可证</a></p>

<p align="center"><a href="README.md">English</a> | 简体中文 | <a href="README.ja.md">日本語</a></p>

---

## Taku OS 是什么？

Taku OS 基于 Android 17 构建，兼容常见 Android 应用。你可以接入自己的模型 API Key（BYOK），或使用 ChatGPT 订阅账号登录，为设备端 Agent 提供模型能力。

大多数手机助手停留在单个应用中等待提问。在 Taku OS 里，Agent 直接运行在系统层，可通过标准 Android 接口、独立后台屏和硬件服务跨应用执行任务；凡是 GUI 能调整的系统设置，Agent 也能通过同一份数据源完成读写。

本仓库以 Apache-2.0 协议开源 Taku OS 的系统组件、Agent UI、SDK、插件宿主、ROM 集成工具及工程文档。上游完整 AOSP/LineageOS 源码树、托管服务端、Taku for Mac 与托管版 Marketplace 独立维护，不在此仓库中。

| 体验方式 | 支持环境 | 入口 |
| --- | --- | --- |
| **真机刷入** | Pixel 9（`tokay`），Android 17 | [手机安装指南](https://docs.taku.ai/zh/quickstart/mobile/) · [最新版本](https://github.com/Taku-OS/taku-os/releases/latest) |
| **ARM64 模拟器** | Apple Silicon（M1+）或支持 KVM 的 ARM64 Linux | [ARM64 镜像](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz) · [模拟器文档](https://docs.taku.ai/zh/os/install/emulator/) |
| **Windows x86_64 模拟器** | Windows x86_64 预览版（不含部分仅 ARM64 模块） | [x86_64 预览版](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) |
| **本地 SDK（30 秒）** | macOS / Linux / Windows，Node.js 22+ | [`docs/first-change.md`](docs/first-change.md)（英文） |

---

## 开始使用

> [!WARNING]
> **研发预览版提示：** Taku OS 处于早期开发阶段，仅供测试与开发使用。预览镜像为面向解锁 Bootloader 的 `userdebug` 构建，使用公开 AOSP 开发密钥（`test-keys`）签名。**刷入后切勿回锁 Bootloader（`fastboot flashing lock`）**，请勿侧载来源不明的 APK，也不要安装在主力机、工作机或网银设备上。

### 选择体验方式

**在 Pixel 9（`tokay`）上体验**

你需要一台电脑、一台已解锁 Bootloader 的 Pixel 9（`tokay`）以及支持数据传输的 USB 线。其他机型尚未完成兼容性验证。刷机前请先备份数据并查看[设备支持状态](https://docs.taku.ai/zh/os/capabilities/status/)（或 [docs/current-status.md](docs/current-status.md)，英文）。

[手机安装指南](https://docs.taku.ai/zh/quickstart/mobile/) · [最新 Pixel 9 版本](https://github.com/Taku-OS/taku-os/releases/latest) · [Recovery 引导包](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-tokay-recovery.zip) · [发布元数据（`latest.json`）](https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json)

**在模拟器中体验**

- **Apple Silicon Mac（M1+）或 ARM64 Linux（KVM）：** [下载 ARM64 模拟器镜像](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz)（[SHA-256](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz.sha256)），参考[模拟器指南](https://docs.taku.ai/zh/os/install/emulator/)。
- **Windows x86_64（预览版）：** [下载 Windows x86_64 模拟器预览版](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738)（注：x86_64 预览版不包含 GMS、输入法、音频引擎和设备端 Codex 等仅 ARM64 模块，详见 [image/emulator/README.md](image/emulator/README.md)，英文）。

**30 秒本地体验 SDK（无需手机或模拟器）**

```sh
git clone https://github.com/Taku-OS/taku-os.git && cd taku-os
node sdk/cli/taku.mjs call methods.list
```

*（若当前 shell 已设置 `TAKU_OS_TRANSPORT` 或 `TAKU_OS_SERIAL`，请先取消设置，或在 macOS/Linux 下加前缀 `env -u TAKU_OS_TRANSPORT -u TAKU_OS_SERIAL`。）*

### 让 Coding Agent 引导安装

将以下提示词粘贴给 Claude Code、Codex 或其他 Coding Agent。执行任何解锁或刷机命令前，请先核对计划步骤。

```text
请阅读 https://github.com/Taku-OS/taku-os/blob/main/docs/agent-setup.md ，帮我在手机或模拟器上安装并配置 Taku OS。
```

### 连接模型并开始定制

Taku OS 启动后，使用自己的 API Key（BYOK）或 ChatGPT 订阅登录。Google 应用和 Play 商店为可选项；部分第三方应用在已解锁或修改过的系统上表现可能不同。

体验之后，可以从[第一次 SDK 改动](docs/first-change.md)（英文）、[Skill/MCP 插件教程](https://docs.taku.ai/zh/os/extensions/first-plugin/)、[系统级 God Mode 插件](docs/plugins/README.md)（英文）或[从源码构建指南](docs/getting-started.md)（英文）开始深入。

---

## 生成式界面与端侧应用创建

说出需求，留下好用的能力。下面精选了 **Pixel 9 真机实录**，完整代码索引见 [docs/cases.md](docs/cases.md)（英文）。

### 在手机上直接生成并安装应用

拍下菜单，说一句要个点单 App。Agent 会在设备端写代码、编译、安装并打开应用，内置菜品图、营养估算和饮食记录。

https://github.com/user-attachments/assets/5259f48b-9422-4ec7-885e-80bacade1df6

<p align="center"><sub>Pixel 9 · 真机录制 · 代码已合入 <code>main</code>（<a href="docs/cases.md#menu-scan-to-ordering-app">代码说明</a>）</sub></p>

---

## 直接调用硬件与系统设置

Taku OS 在明确的权限边界内，通过标准 Android 接口向 Agent 开放手机硬件与系统设置（具体可用范围取决于设备驱动与权限）：

- **直接读写系统设置，无需翻找菜单：** GUI 中可见的设置均通过标准 `settings`、`cmd` 和 `content` 接口向 Agent 开放（例如 `content call --uri content://org.agentos.assistant.open-access --method workspaces/list --arg '{}'`），详见 [docs/agent-open-access.md](docs/agent-open-access.md)（英文）。
- **按描述生成相机滤镜：** 描述想要的画面风格，Agent 在拍摄时直接调整相机滤镜。
- **实时对话翻译：** 耳机收听译文、扬声器播报回复，由 [system/audio-engine](system/audio-engine/README.md)（英文）驱动。
- **传感器与连接接口：** 相机、麦克风、Wi-Fi、蓝牙、定位和运动传感器均通过文档化接口开放，详见 [docs/raw-android-interfaces.en.md](docs/raw-android-interfaces.en.md)（英文）。

---

## 跨应用与主动式 Agent

Agent 不局限于单个应用窗口，可以在独立后台屏跨应用执行任务、在合适时机主动召回收藏内容，并支持随时语音交互。

### 在后台屏跨应用办事

让 Agent 安排四人聚餐。你可以照常用手机，Agent 在后台工作区自动发起 WhatsApp 投票、订位、写入日历并准备好叫车。

https://github.com/user-attachments/assets/2917a0b2-f791-42c5-bc9c-efa541d0e5e1

<p align="center"><sub>Pixel 9 · 真机录制 · 代码已合入 <code>main</code>（<a href="docs/cases.md#group-dinner">代码说明</a>）</sub></p>

---

### Notebook 地点到达主动召回

把帖子存进 Notebook。之后走到帖子提到的地点附近时，Taku 会主动推回原帖并提供步行路线。

https://github.com/user-attachments/assets/38ebb70f-53e5-4d67-9aa1-c3a06513d6c3

<p align="center"><sub>Pixel 9 · 真机录制 · 代码已合入 <code>main</code>（<a href="docs/cases.md#save-a-post-get-reminded-nearby">代码说明</a>）</sub></p>

---

### 实时观看后台屏构建过程

让 Agent 做一个文件上传动效。它会从 Notebook 召回你收藏的动效参考，并在可实时观看的后台屏中搭出 Figma 原型。

https://github.com/user-attachments/assets/405f5043-d434-43f2-9cd4-7b5eeee0f415

<p align="center"><sub>Pixel 9 · 真机录制 · Notebook 与动效技能已合入 <code>main</code> · 桌面桥接审核中：<a href="https://github.com/Taku-OS/taku-os/pull/75">#75</a>（<a href="docs/cases.md#saved-post-to-figma-prototype">代码说明</a>）</sub></p>

---

### 语音与实时入口

- **点击底部语音条**直接说出需求。
- **长按侧键**在任意界面进入语音模式。
- **开启 Live** 与 Agent 实时对话，同时让它在后台执行任务。

<details>
<summary>查看更多网页交互演示（5 个示例数据场景）</summary>

以下录屏来自交互式网页演示（使用示例数据，详见 [docs/cases.md](docs/cases.md#what-taku-os-can-do-web-demo-recordings) 与 [docs.taku.ai/zh/os/capabilities/cases/](https://docs.taku.ai/zh/os/capabilities/cases/)）：

- **动态主页重绘：** [playground-mood.mp4](docs/media/cases/playground-mood.mp4)
- **Feed 植物浇水日记：** [playground-plant.mp4](docs/media/cases/playground-plant.mp4)
- **Feed 内容偏好调节（京都行程）：** [playground-less.mp4](docs/media/cases/playground-less.mp4)
- **跨应用聚餐订位：** [playground-dinner.mp4](docs/media/cases/playground-dinner.mp4)
- **截图生成京都行程面板：** [playground-kyoto.mp4](docs/media/cases/playground-kyoto.mp4)

</details>

---

## 架构

```mermaid
flowchart TD
    Surfaces["交互入口层<br/>(Home / Feed、Agent UI、小组件、语音、镜像视图)"]
    TaskService["任务服务<br/>(统一队列与任务生命周期)"]
    Runtime["设备端 Agent 运行时<br/>(agy acp，由任务服务启动)"]
    Gateway["Gemini 订阅<br/>(Antigravity CLI 登录)"]
    CloudAPI["在线模型 API"]
    Android["Android 系统层<br/>(Shell、Binder、Framework、VirtualDisplayHost、硬件)"]
    SDK["CLI / SDK / 本地扩展<br/>(12 方法能力门面)"]

    Surfaces --> TaskService
    TaskService --> Runtime
    Runtime --> Gateway --> CloudAPI
    Runtime --> Android
    SDK --> Android
```

所有交互入口共用同一套任务服务与生命周期。设备端运行时是 Google Antigravity CLI（`agy acp`），由任务服务启动，用用户自己的 Gemini 订阅调用在线模型（需联网），同时直接调用 Android 系统工具、虚拟显示和硬件能力。完整组件边界与扩展契约见 [ARCHITECTURE.md](ARCHITECTURE.md)（英文）。

---

## 文档

| 主题 | 链接 |
| --- | --- |
| 使用指南、安装与 API 参考 | [docs.taku.ai/zh/os](https://docs.taku.ai/zh/os/) |
| 设备与功能当前状态 | [docs.taku.ai/zh/os/capabilities/status](https://docs.taku.ai/zh/os/capabilities/status/) · [docs/current-status.md](docs/current-status.md)（英文） |
| 真机案例与代码索引 | [docs/cases.md](docs/cases.md)（英文） · [docs.taku.ai/zh/os/capabilities/cases](https://docs.taku.ai/zh/os/capabilities/cases/) |
| Skill / MCP 插件教程 | [docs.taku.ai/zh/os/extensions/first-plugin](https://docs.taku.ai/zh/os/extensions/first-plugin/) |
| 系统级 God Mode 插件宿主 | [docs/plugins/README.md](docs/plugins/README.md)（英文） |
| 仓库工程文档总目录 | [docs/README.md](docs/README.md)（英文） |
| Agent 开放访问契约 | [docs/agent-open-access.md](docs/agent-open-access.md)（英文） · [AGENTS.md](AGENTS.md)（英文） |
| 架构与设计理念 | [ARCHITECTURE.md](ARCHITECTURE.md)（英文） · [PHILOSOPHY.md](PHILOSOPHY.md)（英文） |

---

## 开发与贡献

阅读[入门构建指南](docs/getting-started.md)（英文）配置依赖（`Node.js 22+`、`Python 3.11+`、`JDK 17+`、`kotlinc`、`Android SDK 36`）、运行校验测试（`npm run verify`）并构建各系统组件。

- [完成第一次改动](docs/first-change.md)（英文）— 无需真机即可上手 SDK 与协议。
- [项目结构](docs/project-structure.md)（英文）— 快速定位 `system/`、`core/`、`sdk/`、`adapters/`、`image/` 与 `tooling/`。
- [开发指南](docs/development.md)（英文）— 了解验证检查、工具链与模块依赖。
- [贡献指南](CONTRIBUTING.md)（英文）— 提交 Pull Request 前请先阅读工作流与测试要求。
- [新手任务](docs/contributing-first-tasks.md)（英文）— 浏览适合首次参与的边界明确任务。

---

## 社区与支持

欢迎加入社区交流想法、分享作品或反馈问题：

- **[Discord](https://discord.gg/NYK47Ngucm)** — 与维护者和其他开发者实时交流、展示你的扩展与案例。
- **[GitHub Discussions](https://github.com/Taku-OS/taku-os/discussions)** — 提问、讨论设计与提出新能力建议。
- **[GitHub Issues](https://github.com/Taku-OS/taku-os/issues)** — 报告缺陷与跟踪功能需求。

排障帮助见 [SUPPORT.md](SUPPORT.md)（英文）；安全漏洞请通过 [SECURITY.md](SECURITY.md)（英文）私下报告；所有参与者均需遵守 [社区行为准则](CODE_OF_CONDUCT.md)（英文）。

<details>
<summary>Star History</summary>

[![Star History Chart](https://api.star-history.com/svg?repos=Taku-OS/taku-os&type=Date)](https://www.star-history.com/#Taku-OS/taku-os&Date)

</details>

---

## 许可证

Taku OS 原创源码与文档采用 [Apache-2.0](LICENSE) 许可证。第三方组件保留各自许可证，详见 [NOTICE](NOTICE)。
