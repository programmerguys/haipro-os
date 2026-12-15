# One runtime, five shells

> **2026-12-16: Shell 1 (the -1 page) is removed.** Home has no -1 page; the Agent is the standalone conversation
> Activity (`bridge/StandaloneAgent.kt`), which needs no shell. `OsShell.MINUS_ONE`, the surface broker
> (`bridge/surface/`), `MinusOneReloads` and the `minus_one_surface` switch are gone; four shells remain. Mentions of
> Shell 1 below are historical.

The app runs one ReactHost (red line 1 of the [hot reload execution contract](HOT_RELOAD_EXECUTION_CONTRACT.md)). This page covers the five OS touch points that show that one runtime, and what happens to each of them during a hot cut. It is the "one core, five shells" work. The contract's milestone table is updated separately once the pending PRs land, so this page does not claim a contract row.

| Shell | Where | Tracks | Code |
| --- | --- | --- | --- |
| ~~1 -1 page~~ | removed 2026-12-16 (the Agent is the standalone Activity) | — | — |
| 2 Desktop capsule | Home desktop | L1 GenUI AST rendered natively, or an L2 ReactSurface | `bridge/shells/DesktopCapsuleShell.kt` |
| 3 Edge sidebar | Slides in from a screen edge, over any app | ReactSurface content inside a native slide | `bridge/shells/EdgeSidebarShell.kt` |
| 4 Power-key live shell | `VoiceInteractionService` session | Native overlay today; a ReactSurface can plug in | `home/assistant/VoiceLiveShell.kt` |
| 5 Lock screen | Keyguard and AOD | Surface while the screen is on; Live Update (`Notification.ProgressStyle`, promoted ongoing) while dozing | `bridge/shells/LockscreenDualTrackShell.kt`, `LiveUpdateNotifier.kt` |

Code paths are relative to `system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/` (`bridge/…`) and `…/modules/taku-home/android/src/main/java/org/agentos/agent/` (`home/…`).

## The pool

`FiveShellSurfacePool` (`bridge/shells/`) orchestrates the five shells. It owns no surface itself. It sits on the hot cut's existing `SurfaceLazyInvalidationRegistry`, and it is both the cut's `SurfaceController` and its `HotCutListener`.

- **One host.** A shell registers with the ReactHost its surfaces use. A different host is refused, both at registration and when the shell is woken. A shell that currently shows no React surface reports `null`, which is allowed.
- **Lazy invalidation.** Visibility goes to the registry. At a cut, `HotCutCoordinator` asks the pool to detach every off-screen shell. The pool hands that to the shell on the main thread and returns at once, so a shell that hangs or throws cannot stall the cut. The off-screen shell is now stale. It is remounted only when it is shown again (`setVisible(true)` → `onWake`). Visible shells are restarted in place by the reload and get `onCutCompleted` on the new bundle's first frame. The -1 page is the exception: its `MinusOneFeed` lives in the broker's SurfaceControlViewHost window, and restarted in place it ran the new JS but drew nothing. So around every reload the runtime issues (hot cut, rollback, APK fallback), `MinusOneReloads` stops each -1 surface right before `ReactHost.reload`, so it keeps its last frame, and builds a fresh surface and window once the reload settles. Home receives the new package under the same session id. This happens with or without the pool.
- **Fault isolation.** Every shell callback runs guarded. A throw marks that shell DEGRADED and stale, so the next wake rebuilds it from scratch. Three faults in a row quarantine it: it leaves the registry, later cuts skip it, and it falls back to its native form. `reset(shell)` lets it back in. The other four shells, the launcher and the coordinator are unaffected.
- **Members.** Taku Home's `ReactCardPool` registers the `card:` prefix (`CardHotCutMembership`). Off-screen feed cards and Panel pages are stopped at a cut instead of being restarted by the reload, and are created fresh on their next acquire. This closes the gap listed in contract §4.5.

Per-shell rules, in short:

- **Capsule.** A visible L2 capsule that also has an L1 frame shows L1 while the reload restarts its React surface. It returns to L2 on the first frame, so it never blanks.
- **Lock screen.** Switches are make-before-break. Dozing at a cut only stops a surface that is already stopped; the Live Update is drawn by SystemUI and does not flicker. A surface that cannot start degrades to the Live Update.
- **Edge sidebar.** It claims only touches that start in the edge strip (or on the open panel). Its window is not focusable unless fully open, so the app below keeps focus and its keyboard while the sidebar is closed or being dragged.
- **Power-key live shell.** At every cut during a call it also arms `AudioIoShim` natively, on top of the JS barrier's arm. The reload's teardown of the chat voice focus is therefore held, and the new runtime adopts it, so the call never hangs up. Quarantined, it keeps a native call bar.

## Chat state across a cut

`src/chat/chatHotCutKeeper.ts` mirrors two things into `HotCutStateSnapshot`: the composer draft per conversation (`draft/<session>`) and the reading position per view (`scroll/<view>`, JSON). Each value is at most 16 KB. A draft over the limit is not written, and the older value is removed so a shorter, stale draft can never come back.

- **Draft.** It is mirrored only after the conversation's own draft has been restored, so the composer's blank state during a restore never erases the mirror. Once restored, the mirrored text replaces it if it differs: it is the newest text typed on the device.
- **Position.** It is written at most every 250 ms while scrolling and always at scroll end. It is read back when the view first opens in the new runtime.

## Switches

Everything is off by default; nothing in `bridge/shells` runs and no controller is set. This is the same file-flag policy as the -1 page. On a development build:

```sh
adb shell run-as org.agentos.agent touch files/five_shell_pool         # the pool
adb shell run-as org.agentos.agent touch files/shell_desktop_capsule   # Shell 2
adb shell run-as org.agentos.agent touch files/shell_edge_sidebar      # Shell 3
adb shell run-as org.agentos.agent touch files/shell_voice_live        # Shell 4
adb shell run-as org.agentos.agent touch files/shell_lockscreen        # Shell 5
```

Restart the app after changing a switch; delete the file to switch back. To read the switches: `adb shell run-as org.agentos.agent ls files`. To read live state: `TakuAgent.hotBundleStatus()` has a `fiveShells` object with per-shell `visible`, `stale`, `health`, `faults`, `remounts` and `lastError`, plus the registered member prefixes. The draft and position mirror only runs when hot bundles are on (a trusted key is installed).

## What is not done yet

- Shells 2, 3 and 5 are controllers with Android ports. The views and windows that host them (capsule placement on the desktop, the sidebar overlay window, the keyguard surface window) are not mounted in Home yet. Turning on their switches today registers nothing.
- Shell 4's port has no React surface. It uses the existing native assistant overlay and joins the pool for the audio rule and for visibility.
- Nothing here has run on a device. Everything is covered by JVM and node tests only. Device numbers (cut Commit/Photon with shells on, Live Update promotion on AOD) are still to be collected.
