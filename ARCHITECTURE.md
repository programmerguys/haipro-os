# Taku OS architecture

Taku OS is an Android 17 system with an on-device agent runtime, currently released as a development preview. Original Taku source and documentation are licensed under Apache-2.0. Android app compatibility depends on the app, device, permissions, and tested scenario. Agents operate through standard system interfaces and can work across supported apps.

This page describes how the components fit together. For what has been verified on emulators and physical devices, see [docs/current-status.md](docs/current-status.md).

```mermaid
flowchart TD
    subgraph DeviceRuntime["On-Device Agent Runtime"]
        UI["Surfaces<br/>Home / React Native Agent UI / Widgets / Notifications / Mirror UI"]
        Task["Task Service<br/>(Single Queue &amp; Task Lifecycle)"]
        Codex["agy acp<br/>(Antigravity CLI, ACP over stdio)"]
        Model["Model Connection<br/>Gemini subscription → Google Gemini API"]
        Tools["Phone Tools &amp; Android Shell"]
        System["Android System Tools / Binder / Framework / VirtualDisplayHost"]
        Hardware["Android App Runtime + Installed Apps + Device Hardware"]

        UI --> Task --> Codex
        Codex --> Model
        Codex --> Tools --> System --> Hardware
    end

    subgraph SdkFacade["Host &amp; On-Device SDK Path"]
        Clients["CLI / SDK / Trusted Local Extensions"]
        Facade["Taku Capability Facade<br/>(12 Methods: 3 Metadata, 3 Read-Only Probes, 6 Audio Engine)"]
        Probe["Shared Device Probe &amp; Audio Bridge<br/>→ Android Shell / Task Service / Audio Engine"]

        Clients --> Facade --> Probe --> System
    end
```

## Components

The system comes first, and Android app compatibility is its foundation. The root agent runs with the privileges granted by the system, while the capability SDK gives host scripts and local extensions a stable, versioned call contract.

| Component | Directory | Responsibility |
| --- | --- | --- |
| Capability core & protocol | [`core/`](core/) | 12-method dispatch (`core/methods.json`), protocol validation, and shared device probe |
| SDK & CLI | [`sdk/`](sdk/) | Node.js client, `taku` CLI, and plugin manifest validation |
| Assistant & Task Broker | [`system/assistant/`](system/assistant/README.md) | System-UID task queue, task lifecycle, permission center, and native agent gateway |
| React Native Agent UI | [`system/agent-app/`](system/agent-app/README.md) | Conversation UI, Feed, Home panels, and plugin marketplace client |
| Virtual Displays | [`system/display/`](system/display/README.md) | `VirtualDisplayHost`, background workspaces, and UID-restricted `taku-mirror` socket |
| Memory & Notebook | [`system/memory/`](system/memory/README.en.md), [`system/notebook/`](system/notebook/README.en.md) | Local memory store, screenshot capture, source recall, and arrival reminders |
| Audio & Input | [`system/audio-engine/`](system/audio-engine/README.md), [`system/inputmethod/`](system/inputmethod/README.md) | On-device speech/TTS sessions and Taku IME |
| Plugin Host | [`system/plugins/`](system/plugins/README.md) | God Mode host runtime, registry, rollback, and `taku.root` permission gating |
| Adapters | [`adapters/`](adapters/runtime-contract.md) | Agent runtime contract, Codex legacy runtime, and network client |
| Image & Emulator | [`image/`](image/README.md) | ROM overlays, Pixel 9 (`tokay`) build/OTA scripts, and ARM64/x86_64 emulator tooling |

The capability facade runs in the process that calls the SDK. ADB is the host development transport and the device shell CLI is the on-device entry point; both invoke the same probe and audio bridges. The SDK currently exposes **12 methods** (`core/methods.json`): 3 metadata methods, 3 read-only device probes, and 6 `audio.*` session methods (documented in [docs/protocol.md](docs/protocol.md)). The root agent can access broader capabilities directly through standard Android shell and `content` / `cmd` / `settings` interfaces.

The agent executor is Google's Antigravity CLI in ACP mode (`agy acp`) on the user's own Gemini subscription. The Task Broker starts it as its own child process from a trusted path (`/system_ext/bin/agy`, or the root-only development copy `/data/local/agentos/acp/bin/agy`) and speaks ACP over stdio; agy keeps its Google sign-in in the private profile `/data/local/agentos/acp/home`. There is no separate model gateway. Codex App Server stays in the tree only to read conversations it already owns. System AI scenes (input method, Memory, screen understanding) run on the same Gemini connection through the Broker. The [React Native Agent UI](system/agent-app/README.md) projects the same conversation through a native gateway. [Memory](system/memory/README.en.md) keeps its own store and supplies material and suggestions through the task service and the existing model path. Verify a model change and an agent runtime swap separately; see [adapters/runtime-contract.md](adapters/runtime-contract.md).

Independent screens are held by `VirtualDisplayHost` and `ImageReader`, which keep a `Surface` alive as separate logical displays in one Android system. Input selects a dynamic display ID explicitly, and the main-screen viewer uses the UID-restricted `taku-mirror` abstract Unix socket. Shared app data, single-instance tasks, media rendering, and conflicts between user and agent input still need case-by-case testing; an independent screen is not a separate Android VM, and not every app works on one.

## Extensions and permissions

The repository supports three distinct extension paths, each with its own contract:

- **SDK local extensions** ([`examples/extensions/device-report/README.md`](examples/extensions/device-report/README.md)): Run in the same process as the CLI. Manifest declarations limit which SDK methods are exposed to the extension object, but do not sandbox arbitrary process I/O.
- **Codex Skill & MCP plugins**: Managed through the App Server (`.codex-plugin/plugin.json`). On-device commands and the native UI share the same native RPC. See the [preinstalled agent documentation](system/assistant/assets/skills/taku-open-access/SKILL.md) and [first-plugin tutorial](https://docs.taku.ai/os/extensions/first-plugin/).
- **System / God Mode host plugins** ([`docs/plugins/README.md`](docs/plugins/README.md)): Use a separate host (`\0taku-godmode`), registry, and installed generations supporting JVM/Android DEX code, MCP, install, enable, disable, and rollback. Caller access is gated by peer UID and the App Permission Center (`taku.root`, default `deny`). State is separate from Codex marketplace data.

Manifests and health checks on these paths are not a third-party execution sandbox. Each path's real security boundary is defined by its caller identity, OS process, and permissions.

The task service handles privileged execution for the agent. Home, Voice, the React Native UI running under an ordinary UID, and the on-device open-access provider each have their own call path. Eligibility for an interface comes from its implementation and documentation. The SDK has no network listener and is not a source of truth for tasks.

Harness and Skills provide versioned context, receipts, and skill management. See [docs/agent-harness.md](docs/agent-harness.md), [docs/plugins/README.md](docs/plugins/README.md), and [docs/agent-open-access.md](docs/agent-open-access.md).

## Roadmap

1. Build verifiable interface boundaries from a structured capability catalog and reproducible examples.
2. Keep independent build and test entry points for system components; see [image/README.md](image/README.md).
3. Keep verifying device, vendor, and kernel support, first install and recovery, hardware, and key apps against fixed versions.
4. Advance extension isolation, missing UI wiring, and event coverage in line with product scope, keeping agents and the GUI on the same authoritative data.

The gateway, adapter, skill, and contribution layout draws inspiration from the open-source [OpenClaw](https://docs.openclaw.ai/) agent ecosystem, while Taku OS focuses on the Android system runtime and device capabilities. Third-party attributions live in [NOTICE](NOTICE).

## Agent open access requirement

Taku OS treats agents as users of the phone. Every setting, state, and user-visible data type must have a standard Android command entry that an agent can discover. Whatever the GUI can change, an agent must be able to change too, sharing the same authoritative data and validation. Protecting the system from ordinary third-party apps is not a reason to refuse an agent. Each new setting or feature ships with executable commands, parameters, and error descriptions, updates the preinstalled agent documentation, and is verified on an isolated emulator through both CLI and GUI. Data the upstream does not provide must be reported as unavailable, never faked. See [docs/agent-open-access.md](docs/agent-open-access.md) for current interfaces and remaining gaps.
