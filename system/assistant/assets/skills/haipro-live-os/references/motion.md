# Region edits and transitions

Check the installed base first. This is optional presentation support. Use ordinary TypeScript, React components and
existing system interfaces for the actual behavior. Do not ship a scenario picker, send executable code over the data
bus, or publish per animation frame.

## Inspect, change, verify

Use the [LiveUI commands](liveui.md) through the existing assistant interface. For example, inspect a supported Feed.

```sh
hp liveui/status
hp liveui/read '{"path":"src/minusone/Today.tsx"}'
hp liveui/read '{"path":"src/motion/plan.ts"}'
```

When the base contains these files, the Today module is one editable region. Other modules can be extracted too.
Read the enclosing component and check effects, layout and ownership before changing a file. Use one checked
`liveui/write` per changed file, include the digest returned by `read` in `expectSha256`, and apply them together.

```sh
hp liveui/apply '{"dryRun":true}'
hp liveui/apply '{"summary":"Describe the change in the owner’s words","waitMs":12000}'
hp liveui/status
hp liveui/history '{"limit":2}'
```

Only undo when requested or when reverting this specific trial. Check the active revision and the current workspace first.
For a single isolated topmost revision use `hp liveui/undo '{"steps":1,"waitMs":12000}'`. Preserve unrelated edits.
A checked build has not been applied. An installed revision does not prove that its destination is visible. Test the new
interaction from its real entry point. For a busy, pending or timed-out cut, inspect status again before any retry.

## Choosing motion

* Use stable identity for an object and a separate identity for each of its views. Never encode versions in a React key.
  In Feed, `objectId` is the row key and `id` addresses the repository. Use the [quantity conventions](livedata.md)
  for trusted measures. No directional motion for seat numbers, gates, or change of subject.
* Keep a single non-collapsible region marker in the embedded Feed. Set its nativeID to
  `motion-revision:` plus a short module evaluation stamp. Keep the parent `taku-live-feed` marker and its watchdog hook.
  Use `motion:` plus a stable, opaque token on a plain non-collapsible ViewGroup for each public landmark. Tokens must
  be unique within the window, 1–128 characters, and contain no private values. Home supplies `motionKey` for the
  public row wrapper. Skip missing, sensitive, transformed or nested landmarks. Never anchor a live editor or credentials.
* The Android host measures old and new visible landmarks and places new views before drawing. Large size changes
  use alignment and a local reveal to keep glyphs intact. A change without geometry can stay still. The contract
  covers the embedded Feed only. The host cannot move a view into another application without a real shared boundary.
* For a custom drawing in one coordinate space, use `planMotion(before, after, intent)` from `src/motion/plan.ts`.
  Each measured node supplies id, scope, objectId, surface, x, y, width and height. Optional field and visual values
  describe meaning and appearance. Match only the same owner and actual object. Set sensitive to suppress animation.
  Links supply explicit from/to relations including splits or merges. Focus selects a primary change. LayoutMs is
  bounded to 120–350 ms. Author code can draw its own path. A hint never confers access or makes another surface
  visible. Across hosts, let the real host validate both leases and coordinate spaces. Without that, skip the transfer.
* Honor system motion preferences, stop superseded drivers, keep the user’s place, and never retain stale private pixels.
  Verify the frame before the change, intermediate frames and final interaction, including a reverse update.
  In release builds a one-file overlay still goes through the signed single-host reload. True module HMR is development only.
