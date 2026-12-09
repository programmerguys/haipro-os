# Taku OS documentation

These are the engineering docs for this repository. For user-facing installation guides, tutorials, and generated API references, visit [docs.taku.ai/os](https://docs.taku.ai/os/) ([简体中文](https://docs.taku.ai/zh/os/)).

## Start here

- [Set up Taku OS (for AI agents)](agent-setup.md): live-manifest setup runbook for coding agents and manual installs
- [Getting started](getting-started.md): prerequisites, building from source, and running verification checks
- [Your first change](first-change.md): a 10-minute phone-free SDK exercise
- [Developer loop](developer-loop.md): day-to-day extension and verification workflow
- [Development](development.md): checks, toolchains, and module dependencies
- [Project structure](project-structure.md): complete map of repository modules
- [Current status](current-status.md): verified capabilities and device/emulator coverage
- [Real-device cases](cases.md): published Pixel 9 demo videos and the code behind each step
- [Contributing first tasks](contributing-first-tasks.md): scoped starter tasks for new contributors

## Reference & contracts

- [Protocol](protocol.md): the 12-method developer SDK protocol and parameter schemas
- [Versioning](versioning.md): version numbers and release rules
- [Raw Android interfaces](raw-android-interfaces.en.md) ([pointer](raw-android-interfaces.md)): standard Android commands and system interfaces on device
- [Android API guide](android-api-guide.md): capability catalog and Android interface guide
- [System AI data contract](system-ai-data-contract.md): structured data contract for System AI consumers
- [Hot reload execution contract](HOT_RELOAD_EXECUTION_CONTRACT.md) (中文): HaiPro OS hot reload v2.0 gates, red lines, micro-milestone DoD and status table; single source of truth
- [L1 GenUI AST lane](genui-ast.md): `haipro.genui-ast/1` binary AST patches for AI cards and widgets, TS diff compiler, Kotlin patch engine and native renderer
- [One runtime, five shells](one-runtime-five-shells.md): the five OS touch points (-1 page, desktop capsule, edge sidebar, power-key live shell, lock screen) on the single ReactHost; pool, lazy invalidation, fault isolation, switches and status
- [Local socket security](local-socket-security.md): peer-UID and permission gating for on-device abstract sockets
- [Security hardening audit (2026-12-03)](archive/security-hardening-audit-2026-12-03.md) & [hardening todo](archive/security-hardening-todo-2026-12-03.md) (中文, archived): Enforcing SELinux, non-root daemon, and `user/release-keys` verification audit and tracking checklist, recorded before the local model gateway was removed
- [Feed recommendation API](feed-recommendation-api.en.md) ([中文](feed-recommendation-api.md)): Feed ranking and recommendation contract
- [Standards](standards.md): repository quality, security, and documentation gates
- [Third-party materials](third-party-materials.md): upstream provenance and license boundaries

## Agents, runtime & extensions

- [Agent module](agent-module.md): assistant session, runtime orchestration, and UI gateway
- [Agent harness](agent-harness.md): versioned context, receipts, and skill lifecycle
- [Agent open access](agent-open-access.md): OS-wide agent access contract and interface parity
- [Extensibility](extensibility.md): extension model and design boundaries
- [Plugins](plugins/README.md): system / God Mode plugin host, manifests, and examples (see also [Skill/MCP tutorial](https://docs.taku.ai/os/extensions/first-plugin/))
- [HaiPro OS Phase 2](haipro-phase2.md): HaiPro fork work-item board, heartbeat engine, and remote node bridge
- [HaiPro OS Phase 3](haipro-phase3.md): HaiPro personal facts, cards and places, and the morning brief
- [HaiPro OS Phase 4](haipro-phase4.md): HaiPro Taku Connect transport for remote nodes, durable event pull, and controlled async task templates
- [HaiPro Connect](haipro-connect.md): self-hosted HaiPro Connect control plane, relay, desktop daemon and loopback gate (Go), protocol-compatible with the Phase 4 phone client
- [HaiPro ambient perception](haipro-ambient.md): standard perception events from the phone and Mac nodes, owner rules and noise control, and delivery into the single chat
- [Proactive event bus](proactive-event-bus.md): conversation bindings, cadences, waits, cron, proposals, and first-party sources
- [Proactivity trigger design](proactivity-trigger-design.md): screen hint triggers and observer model
- [Notebook reference interface](notebook-reference.md): exact-source recall, image grants, video samples, and Figma motion skill
- [Background workspaces](background-workspaces.en.md) ([中文](background-workspaces.md)): multi-display background execution and assistant workspace management
- [Dedicated screens status](dedicated-screens-status.md) & [UI fields](dedicated-screens-ui-fields.md): dedicated display surface state and schema

## Subsystems & UI specifications

- [Assistant composer](assistant-composer.md) & [entry voice spec](assistant-entry-voice-spec.md): voice bar, side-button entry, and composer interaction
- [Assistant recovery](assistant-recovery.md) & [session removals](session-removals.md): failure recovery, reconnect, and session lifecycle
- [Panel rebuild spec](panel-rebuild-spec.md): implemented Panel contract, cutover requirements, and acceptance evidence
- [Generative UI composition state spec](generative-ui-composition-state-spec.md): compositional state machine for generated UI surfaces
- [Audio engine spec](audio-engine-spec.md) & [progress](audio-engine-progress.md): on-device speech, TTS, and `audio.*` sessions
- [Dynamic Island architecture](dynamic-island-architecture.md), [developer guide](dynamic-island-developer.md) ([中文](dynamic-island-developer.zh-CN.md)), [v2 spec](dynamic-island-v2-spec.md), [handoff](dynamic-island-handoff.md), [chat handoff spec](dynamic-island-chat-handoff-spec.md), [lock screen spec](dynamic-island-lock-screen-spec.md), and [progress](dynamic-island-progress.md)
- [Lock screen](lock-screen.md): lock screen integration and notification cards, with the [notifications developer guide](lock-screen-notifications-developer-guide.md) and [notification AI actions](notification-agent-actions.md)

## Operations, releases & testing

- [Release manifests](releases/README.md): Pixel 9 (`tokay`) manifests and cloud builder release pipeline
- [Agent app releases](agent-app-releases.md): `agent-ui` release channels and historical stable registry
- [Pixel 9 test updates](pixel9-test-updates.md): device testing and OTA verification workflow
- [L3 APK push](l3-apk-push.md): fast incremental APK iteration on device/emulator
- [Google services](google-services.md): optional GMS and Play Store integration notes
- [Acceptance](acceptance.md) & [scenario acceptance](scenario-acceptance.md): system acceptance definitions and scenario baselines
- [OpenTable reconnect verification](dining-booking-reconnect-verification.md)
- [Source migration](source-migration.md): upstream component migration notes
- [Ecosystem strategy](ecosystem-strategy.md): contributor tracks and public contract principles

## Project & archive

- [Architecture](../ARCHITECTURE.md) · [Philosophy](../PHILOSOPHY.md) · [Contributing](../CONTRIBUTING.md) · [Changelog](../CHANGELOG.md)
- [Pitfalls](pitfalls/README.md): common Android/mobile development pitfalls
- [Archived notes & pre-launch records](archive/README.md): dated milestone investigations and pre-launch checklists
- [OS versioning research](research/os-versioning-2026-10-25.md): historical research notes on ROM versioning strategy
- [Review & acceptance logs](reviews/HISTORICAL-LANGUAGE.md): historical verification records
