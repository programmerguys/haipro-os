---
name: taku-app-development
description: Build, install or modify apps on Taku Android. Use when the user wants an app made, e.g. 帮我做一个记分 App、轻量原生 App、装到桌面的小 App、做个计时器 APK、做个小工具、开发安卓应用, or "build me a tally app" - a native lightweight APK compiled, signed and installed on the phone in seconds by /system_ext/etc/taku/app-kit/build-native.sh, a React light app, or an ordering app from a scanned or attached menu photo. Choose the route from the actual device tools and the requested experience. Every tool or app the user will keep using, including a small timer, tracker or a former sidebar HTML tool, is a native APK built here.
---

For new or modified interfaces, follow the shared [Taku design defaults](../haipro-live-os/references/design.md)
and [visual review](../haipro-live-os/references/design-review.md) when present. Use the target app's native
resources and navigation. Honor the user's choices. Desktop-specific layouts belong on the desktop.

Use the current Taku conversation and existing execution tools. Inspect the Harness environment and actual paths before choosing a route. Do not start another model process.

Before starting app development, mark the current active turn as an app-build workflow using
`content://org.agentos.agent.home-assistant`. Read `assistant/get` for `threadId` and
`turn.turnId`, and confirm they are this conversation/turn; never label another conversation.
Call `assistant/app-build` with `{"threadId":"THREAD","turnId":"TURN","active":true}`.
Only this explicit app-development marker shows the **Building...** compact island. Ordinary
chat, speech recognition, searches, errors and approval waits never show that capsule.
In a final cleanup step call the same method with `active:false`. Turn completion, failure,
interruption, approval waiting and changing turns also suppress the capsule automatically.
The marker affects presentation only; it never starts a build or changes task execution.
If the current UI session is unavailable, continue the actual work without inventing a status.

When the user asks to build an ordering app from a menu, follow
[the Menu Scan workflow](references/menu-scan.md). A request such as "Build an app for me"
also qualifies when the current turn supplies a readable menu as its source and the user gives
no other purpose. Use the ROM menu template for both Menu Scan and manually attached menu photos.
The on-device compiler and signing tools must be provisioned separately. Use the photo and any
available OCR rows for content and estimate serving nutrition.
After the toolchain preflight, start the source lookup as soon as the branch and dish names
are confirmed. Prepare the dish details while the lookup is running if the tool returns a session.

For requests outside the Menu Scan workflow, choose based on the task:
- An app the user installs and opens from the home screen (a score keeper, counter, timer, habit log, a "light native app"), native Android components or a standalone APK: use the on-device Java toolchain. This is the default for "做一个 … App" when the toolchain preflight in [native.md](references/native.md) passes; follow that file for the project layout, the one build command and the acceptance checks.
- Lightweight utility or interactive page: when the React app-kit host, esbuild and API service are actually installed under `/data/local/agentos/light-app-lab/free-app-kit`, write real JSX and business code. Read the kit's `api/generation-contract.txt` and relevant seed interfaces before using them. UI and Agent calls share the business API.
- Anything the user will keep using (a timer, tracker, checklist or other small tool, including a request for a sidebar or single-file HTML tool) is a native APK from the on-device Java toolchain above. HaiPro OS hosts no HTML mini apps and has no `miniapps/*` calls, so never publish a page as an app.
- Doric and HapJS are historical alternatives. Use them only when the required host/toolchain is present and they suit the user request; do not imply that they ship with every Taku image.

Keep source, app data and build artifacts in the selected application's directory. Generate
project-specific business logic for general app development. Preserve existing application data
on requested updates. Distinguish build success, installation, UI interaction and actual
system/API results. A generated ordinary APK does not inherit Agent root permissions.

When tools or dependencies are absent, identify the missing component explicitly and use an available route that still meets the request, or explain the required setup. Do not copy account state or personal signing material. Do not claim every Android API or arbitrary Gradle project is supported.

For native plugin management, the device command `taku-plugin list` exposes the same workspace catalog, version and enabled state as the plugin screen. `taku-plugin status` shows MCP status. Use `taku-plugin install MARKETPLACE_PATH NAME`, `taku-plugin enable ID`, `taku-plugin disable ID`, or `taku-plugin uninstall ID`. Successful mutations reload MCP; exit 2 means the mutation succeeded but reload failed, so inspect state before retrying. Upgrade and rollback are not available. Third-party MCP currently runs with root runtime privileges; only use trusted sources.
