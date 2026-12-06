> [!IMPORTANT]
> **HaiPro OS — 基于开源 [Taku OS](https://github.com/Taku-OS/taku-os) 的个人定制款镜像 / Personal Custom Fork of [Taku OS](https://github.com/Taku-OS/taku-os)**
>
> **强烈推荐优先访问和使用官方 [Taku OS (`Taku-OS/taku-os`)](https://github.com/Taku-OS/taku-os)！**
> 本仓库是 [@programmerguys](https://github.com/programmerguys) 基于 Taku OS 打造的**个人日常工作流定制版镜像**，完整保留 Taku OS 的核心系统架构、包名与安全隔离，仅在独立定制层叠加了个人助理工作流实验特性（持久化任务板与心跳、个人动态资产库、隔离沙箱 Mini Apps、晨间简报、以及自托管 Connect 跨机通道；详见 [`flavors/haipro/`](flavors/haipro/README.md)）。如果你希望获得官方稳定发布、完整社区支持与最新通用能力，请直接前往 **[👉 Taku OS 官方仓库](https://github.com/Taku-OS/taku-os)**。
>
> *Looking for the official release? **We strongly recommend starting with [Taku OS (`Taku-OS/taku-os`)](https://github.com/Taku-OS/taku-os)**. This repository is a personal custom fork layering an opinionated personal-agent workflow (`flavors/haipro/`) on top of upstream Taku OS. All original Taku OS documentation is preserved in full below.*

---

<h1 align="center">Taku OS</h1>

<p align="center"><img src="docs/media/taku-os-banner.webp" alt="Taku OS — Every era needs its OS, for your phone" width="100%"></p>

<p align="center"><strong>An open-source operating system for your phone, built for the AI era.</strong></p>

<p align="center">AI runs as part of the operating system. The on-device agent works across supported apps, generates new apps on demand, accesses your camera and sensors, and coordinates background workspaces within explicit permission boundaries.</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue.svg" alt="License: Apache-2.0"></a>
  <a href="https://github.com/Taku-OS/taku-os/releases/latest"><img src="https://img.shields.io/github/v/release/Taku-OS/taku-os?label=Latest%20Release" alt="Latest Release"></a>
  <a href="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml"><img src="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://discord.gg/NYK47Ngucm"><img src="https://img.shields.io/badge/Discord-Join%20Community-5865F2?logo=discord&logoColor=white" alt="Discord"></a>
  <a href="https://trendshift.io/repositories/374755"><img src="https://img.shields.io/badge/Trendshift-Trending-orange" alt="Trendshift"></a>
</p>

<p align="center"><a href="#get-started">Get started</a> · <a href="https://docs.taku.ai/os/">Docs</a> · <a href="https://github.com/Taku-OS/taku-os/releases">Releases</a> · <a href="https://taku.ai">Website</a> · <a href="https://discord.gg/NYK47Ngucm">Discord</a> · <a href="LICENSE">License</a></p>

<p align="center">English | <a href="README.zh-CN.md">简体中文</a> | <a href="README.ja.md">日本語</a></p>

---

## What is Taku OS?

Taku OS is built on Android 17 and runs regular Android apps. Connect your own model API key (BYOK) or sign in with a ChatGPT subscription to power the on-device agent.

Most phone assistants stay inside one app and wait for a question. In Taku OS, the agent lives inside the system and uses standard Android interfaces, background displays, and hardware services directly. Tasks can span apps, camera input, and system settings, and every setting exposed to the GUI is also reachable by the agent through the same source of truth.

This repository open-sources the Taku OS system components, agent UI, SDK, plugin host, ROM integration tooling, and engineering documentation under Apache-2.0. The full upstream AOSP/LineageOS source tree, hosted server-side services, Taku for Mac, and the hosted Marketplace are maintained separately and are not part of this repository.

| Way to try | Supported target | Where to start |
| --- | --- | --- |
| **Physical phone** | Pixel 9 (`tokay`), Android 17 | [Mobile quickstart](https://docs.taku.ai/quickstart/mobile/) · [Latest release](https://github.com/Taku-OS/taku-os/releases/latest) |
| **ARM64 emulator** | Apple Silicon (M1+) or ARM64 Linux (KVM) | [ARM64 image](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz) · [Emulator guide](https://docs.taku.ai/os/install/emulator/) |
| **Windows x86_64 emulator** | Windows x86_64 preview (subset of ARM64 modules) | [x86_64 preview release](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) |
| **Local SDK (30 seconds)** | macOS / Linux / Windows with Node.js 22+ | [`docs/first-change.md`](docs/first-change.md) |

---

## Get started

> [!WARNING]
> **Research Preview:** Taku OS is in early development for testing and engineering work. Preview ROMs are `userdebug` builds signed with public AOSP development keys (`test-keys`) for unlocked bootloaders. **Never re-lock the bootloader (`fastboot flashing lock`) after flashing**, do not sideload untrusted APKs, and do not install Taku OS on a primary work or banking phone.

### Choose how to try Taku OS

**On a Pixel 9 (`tokay`)**

You need a computer, a Pixel 9 (`tokay`) with an unlocked bootloader, and a data-capable USB cable. Other Android models are not verified yet. Back up your phone and check [device status](https://docs.taku.ai/os/capabilities/status/) (or [docs/current-status.md](docs/current-status.md)) before flashing.

[Mobile quickstart guide](https://docs.taku.ai/quickstart/mobile/) · [Latest Pixel 9 release](https://github.com/Taku-OS/taku-os/releases/latest) · [Recovery helper](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-tokay-recovery.zip) · [Release manifest (`latest.json`)](https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json)

**In an emulator**

- **Apple Silicon Mac (M1+) or ARM64 Linux with KVM:** [Download the ARM64 emulator image](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz) ([SHA-256](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz.sha256)) and follow the [Emulator guide](https://docs.taku.ai/os/install/emulator/).
- **Windows x86_64 (Preview):** [Download the Windows x86_64 emulator preview](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) (note: ARM64-only modules such as GMS, IME, Audio Engine, and the on-device Codex runtime are omitted on x86_64; see [image/emulator/README.md](image/emulator/README.md)).

**Try the SDK locally in 30 seconds (no phone required)**

```sh
git clone https://github.com/Taku-OS/taku-os.git && cd taku-os
node sdk/cli/taku.mjs call methods.list
```

*(If `TAKU_OS_TRANSPORT` or `TAKU_OS_SERIAL` is already set in your shell, unset them or prefix `env -u TAKU_OS_TRANSPORT -u TAKU_OS_SERIAL` on macOS/Linux.)*

### Let your coding agent guide the setup

Paste the prompt below into Claude Code, Codex, or another coding agent. Review each command before approving any unlock or flash step.

```text
Read https://github.com/Taku-OS/taku-os/blob/main/docs/agent-setup.md and set up Taku OS for me on my phone or in the emulator.
```

### Connect a model and build

Once Taku OS boots, sign in with your own API key (BYOK) or ChatGPT subscription. Google apps and the Play Store are optional; some third-party apps behave differently on unlocked or modified devices.

From there, explore [your first SDK change](docs/first-change.md), build a [Skill/MCP plugin](https://docs.taku.ai/os/extensions/first-plugin/), write a [system God Mode plugin](docs/plugins/README.md), or modify OS components using [docs/getting-started.md](docs/getting-started.md).

---

## Generative UI & On-Device Apps

Describe what you need and keep what works. Below are curated **Pixel 9 real-device recordings**; see [docs/cases.md](docs/cases.md) for the code behind every video.

### Build an app on the phone

Photograph a menu and ask for an app. The agent writes the code, compiles it on device, installs it, and opens an ordering app with dish photos, nutrition estimates, and a meal log.

https://github.com/user-attachments/assets/5259f48b-9422-4ec7-885e-80bacade1df6

<p align="center"><sub>Pixel 9 · real device · code on <code>main</code> (<a href="docs/cases.md#menu-scan-to-ordering-app">code breakdown</a>)</sub></p>

---

## Direct Hardware & System Control

Taku OS exposes phone hardware and system settings to the agent through standard Android interfaces under explicit permission boundaries (availability depends on device drivers and permissions):

- **System settings without hunting through menus:** Every setting exposed in the GUI is also reachable by the agent through standard `settings`, `cmd`, and `content` interfaces (for example, `content call --uri content://org.agentos.assistant.open-access --method workspaces/list --arg '{}'`). See [docs/agent-open-access.md](docs/agent-open-access.md).
- **Camera filters on demand:** Describe the look you want and the agent adjusts camera filters while you shoot.
- **Live conversation translation:** Hear another language translated in your earbuds and play translated replies through the speaker, powered by [system/audio-engine](system/audio-engine/README.md).
- **Sensors & connectivity:** Camera, microphone, Wi-Fi, Bluetooth, location, and motion sensors are reachable through documented interfaces in [docs/raw-android-interfaces.en.md](docs/raw-android-interfaces.en.md).

---

## Cross-App & Proactive Agent

The agent is not confined to one app window. It works across apps on background displays, recalls saved context when relevant, and stays reachable by voice.

### Multi-app tasks on a background screen

Ask for a group dinner. While you keep using your phone, the agent runs a poll in WhatsApp, books a table, adds the event to your calendar, and prepares a ride on a background workspace.

https://github.com/user-attachments/assets/2917a0b2-f791-42c5-bc9c-efa541d0e5e1

<p align="center"><sub>Pixel 9 · real device · code on <code>main</code> (<a href="docs/cases.md#group-dinner">code breakdown</a>)</sub></p>

---

### Location-aware recall from Notebook

Save a social post to Notebook. When you later walk near the place it mentions, Taku brings the original post back and offers directions.

https://github.com/user-attachments/assets/38ebb70f-53e5-4d67-9aa1-c3a06513d6c3

<p align="center"><sub>Pixel 9 · real device · code on <code>main</code> (<a href="docs/cases.md#save-a-post-get-reminded-nearby">code breakdown</a>)</sub></p>

---

### Watch the agent build in real time

Ask for a file-upload animation. The agent recalls your saved motion reference from Notebook and builds a Figma prototype on a background screen you can watch live.

https://github.com/user-attachments/assets/405f5043-d434-43f2-9cd4-7b5eeee0f415

<p align="center"><sub>Pixel 9 · real device · Notebook &amp; motion skill on <code>main</code> · desktop bridge in review: <a href="https://github.com/Taku-OS/taku-os/pull/75">#75</a> (<a href="docs/cases.md#saved-post-to-figma-prototype">code breakdown</a>)</sub></p>

---

### Voice & live entry

- **Tap and speak** from the bottom voice bar.
- **Hold the side button** to enter voice mode from any screen.
- **Go Live** to talk in real time while the agent works in the background.

<details>
<summary>More interactive web-demo clips (5 scripted playground scenes)</summary>

These clips were recorded from the interactive web playground using sample data (see [docs/cases.md](docs/cases.md#what-taku-os-can-do-web-demo-recordings) and [docs.taku.ai/os/capabilities/cases/](https://docs.taku.ai/os/capabilities/cases/) for full context):

- **Dynamic home screen:** [playground-mood.mp4](docs/media/cases/playground-mood.mp4)
- **Plant diary in Feed:** [playground-plant.mp4](docs/media/cases/playground-plant.mp4)
- **Feed priority tuning (Kyoto trip):** [playground-less.mp4](docs/media/cases/playground-less.mp4)
- **Group dinner booking flow:** [playground-dinner.mp4](docs/media/cases/playground-dinner.mp4)
- **Screenshot to Kyoto travel panel:** [playground-kyoto.mp4](docs/media/cases/playground-kyoto.mp4)

</details>

---

## Architecture

```mermaid
flowchart TD
    Surfaces["Interaction Surfaces<br/>(Home / Feed, Agent UI, Widgets, Voice, Mirror UI)"]
    TaskService["Task Service<br/>(Single Queue &amp; Task Lifecycle)"]
    Runtime["On-Device Agent Runtime<br/>(agy acp, started by the Task Broker)"]
    Gateway["Gemini Subscription<br/>(Antigravity CLI sign-in)"]
    CloudAPI["Online Model APIs"]
    Android["Android System Layer<br/>(Shell, Binder, Framework, VirtualDisplayHost, Hardware)"]
    SDK["CLI / SDK / Local Extensions<br/>(12-Method Capability Facade)"]

    Surfaces --> TaskService
    TaskService --> Runtime
    Runtime --> Gateway --> CloudAPI
    Runtime --> Android
    SDK --> Android
```

All interaction surfaces share one task service and task lifecycle. The on-device runtime is Google's Antigravity CLI (`agy acp`), started by the task service; it sends model requests to Gemini on the user's own subscription (requiring network connectivity), while calling Android system tools, virtual displays, and hardware directly. See [ARCHITECTURE.md](ARCHITECTURE.md) for component boundaries and extension contracts.

---

## Documentation

| Audience / Topic | Link |
| --- | --- |
| User guides, installation & API reference | [docs.taku.ai/os](https://docs.taku.ai/os/) |
| Device & feature compatibility status | [docs.taku.ai/os/capabilities/status](https://docs.taku.ai/os/capabilities/status/) · [docs/current-status.md](docs/current-status.md) |
| Real-device case studies & source map | [docs/cases.md](docs/cases.md) · [docs.taku.ai/os/capabilities/cases](https://docs.taku.ai/os/capabilities/cases/) |
| Skill & MCP plugin tutorial | [docs.taku.ai/os/extensions/first-plugin](https://docs.taku.ai/os/extensions/first-plugin/) |
| System / God Mode plugin host | [docs/plugins/README.md](docs/plugins/README.md) |
| Repository engineering docs index | [docs/README.md](docs/README.md) |
| Agent open-access contract | [docs/agent-open-access.md](docs/agent-open-access.md) · [AGENTS.md](AGENTS.md) |
| Architecture & design philosophy | [ARCHITECTURE.md](ARCHITECTURE.md) · [PHILOSOPHY.md](PHILOSOPHY.md) |

---

## Development & Contribution

Start with the [Getting Started Guide](docs/getting-started.md) to set up prerequisites (`Node.js 22+`, `Python 3.11+`, `JDK 17+`, `kotlinc`, `Android SDK 36`), run verification tests (`npm run verify`), and build individual system components.

- [Make your first change](docs/first-change.md) — Explore the SDK and protocol without a physical device.
- [Project structure](docs/project-structure.md) — Navigate `system/`, `core/`, `sdk/`, `adapters/`, `image/`, and `tooling/`.
- [Development guide](docs/development.md) — Review verification checks, toolchains, and module dependencies.
- [Contributing guide](CONTRIBUTING.md) — Read workflow, testing, and PR guidelines before opening a pull request.
- [Good first tasks](docs/contributing-first-tasks.md) — Browse scoped starter contributions.

---

## Community & Support

Join the community to share what you are building, ask questions, or report bugs:

- **[Discord](https://discord.gg/NYK47Ngucm)** — Chat with maintainers, meet other developers, and share demos.
- **[GitHub Discussions](https://github.com/Taku-OS/taku-os/discussions)** — Ask design questions and propose new capabilities.
- **[GitHub Issues](https://github.com/Taku-OS/taku-os/issues)** — Report bugs and track feature requests.

For troubleshooting, see [SUPPORT.md](SUPPORT.md). Report security vulnerabilities privately via [SECURITY.md](SECURITY.md). All participants follow the [Code of Conduct](CODE_OF_CONDUCT.md).

<details>
<summary>Star History</summary>

[![Star History Chart](https://api.star-history.com/svg?repos=Taku-OS/taku-os&type=Date)](https://www.star-history.com/#Taku-OS/taku-os&Date)

</details>

---

## License

Taku OS original source code and documentation are licensed under [Apache-2.0](LICENSE). Third-party components retain their respective licenses as listed in [NOTICE](NOTICE).
