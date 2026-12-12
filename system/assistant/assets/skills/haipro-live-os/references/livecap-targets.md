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
