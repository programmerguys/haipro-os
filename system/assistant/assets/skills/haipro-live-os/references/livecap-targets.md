# Native target evidence

Inspect a managed task region in the current Agent application process with a trusted caller (root, system, ADB shell, the same UID or a platform-signed system component). No arguments, filter or mutation is accepted.

```sh
content call --uri content://org.agentos.agent.home-assistant --method livecap/targets --arg '{}'
```

The provider's JSON envelope has `ok` and `result`. The result is `haipro.live-targets/1`, with `clock: "elapsedRealtimeNanos"` and `targets[]`. A nontrusted caller receives `PERMISSION_DENIED`, even if a third-party scope was granted. Nonempty arguments yield `INVALID_ARGUMENT`. An older host may reject the method. An empty array means this process has no retained native view events. Do not infer a successful display from it.

Each row identifies a native view binding with `surfaceId`, `bindingId`, `mountEpoch` and `renderRev`. Task references are opaque identifiers. Other arbitrary surface or binding strings are hashed. No lease token, text, action argument or visible content is returned. The region render revision is independent of the capability registry's root revision.

- `active` means a matching native view is still bound to the current writer and revision. A hidden window may remain bound. `unbound` marks detached or superseded history, retained for at most 32 prior bindings. All evidence is lost on process death.
- `boundAtNs` records the native render binding. `drawnAtNs` records its first nonempty, visible-area native draw. It remains null until that draw.
- `actionAtNs` is the latest dispatch of a matching native action after a draw. `actionCount` counts these dispatches. `actionSha256` hashes the event, verb and node identifier. Read the business result separately to verify that the action succeeded.
- `phase` is `bound`, `drawn`, `action` or `unbound`. `present` is always null. No row is proof of compositor presentation or G4 Photon.

For a click test, compare the exact active row and action count before and after physical input. If the click caused a view change, inspect the same tuple in unbound history. Require an independent expected-action result and independent on-screen evidence. Do not compare these nanoseconds with wall-clock timestamps.

## Runtime loaded by this Agent process

Use the same trusted Home provider to check the running host before attempting a hot cut. This is a read-only query. It does not provision a key, start a reload, promote a staged build or opt into automatic updates.

```sh
content call --uri content://org.agentos.agent.home-assistant --method livecap/runtime --arg '{}'
```

Only an absent argument, a blank string or an empty JSON object is accepted. Nonempty extras or arguments return `INVALID_ARGUMENT`. Untrusted callers receive `PERMISSION_DENIED`. An older host can return `UNKNOWN_METHOD`. Check the outer `ok` and the result schema `haipro.live-runtime/1`.

- `state` is `uninitialized` when this process has no hot bundle manager, `unknown` when the snapshot changed during the read or could not be read, and `loaded` when the manager was sampled. Both unavailable states have null evidence fields. A loaded manager can have no trusted keys or no JS launch.
- `hostAbi` is the native hot bundle ABI. `trustedKeys` lists only public key IDs loaded into this process. Compare the broker's device key ID against this list. Changing the on-disk trust document does not update an already initialized manager.
- `enabled` requires loaded trust and an inactive disable flag. `autoCut` additionally requires a real slot directory and a regular opt-in file. Neither may be a symbolic link. `autoCutReady` also requires the coordinator, trigger and inbox watcher to be installed without a reported watch loss. Removing a disable flag after startup may leave these components absent. This is installation evidence only. Verify actual delivery separately.
- `plan` is null before a launch has been selected. Otherwise it contains `buildId` (null for the APK fallback), `layout` (`single`, `split-hbc` or `split-hbc-overlay`), `launchAt` (launch identity in wall-clock milliseconds), `delivered` and `committed`. Check the expected build and launch together. A later pending candidate cannot replace these fields before it is selected.
- `delivered` means the loader has handed this exact launch to React Native. `committed` is true or false only for the matching delivered slot and persistent launch. A null value means the APK fallback or an unconfirmed commit. A previously committed slot can be launched again with its committed state already set. Use separate target evidence for actual drawing, presentation and interaction.
