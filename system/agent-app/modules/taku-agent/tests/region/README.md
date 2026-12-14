# Android L1 region regression

This is a non-shipping, test-only application. The probe compiles the production AST codec, store, patch engine, renderer and Android View adapter from this checkout. It declares no permissions, has no launcher entry, and uses a local test key. It must run on a dedicated hardware-accelerated emulator, API 36 or newer, with an unlocked screen at least 1100 px high. Do not point it at a phone or an existing user session.

Run from the repository root with the project JDK, Kotlin compiler and SDK already installed. Pass the serial of your own idle test emulator.

```sh
bash system/agent-app/modules/taku-agent/tests/region/build.sh
bash system/agent-app/modules/taku-agent/tests/region/run.sh "$EMULATOR_SERIAL"
```

The activity runs a fixed-size region beside a focused editor with a selection. It sends a changed action binding, a color change, the same color again, a fourth child and a new gap. It compares PixelCopy results inside each region and records whether the three pre-existing children requested layout immediately after each commit. A and B contain wrapper measure, layout and dispatchDraw counts. Wrap-level counts cannot tell which individual descendant display lists the GPU recomposited. PixelCopy measures the window's buffers, not physical display time. The software keyboard and blinking cursor are intentionally suppressed for stable captures.

The action case checks a binding change using performClick. It neither loads executable code nor validates a physical touch. The probe bypasses neither the production hot-bundle loader nor its policy because it never loads a hot bundle. It makes no performance claim. One failing assertion, a missing report or an unsupported target fails the script.

## Visible hot-cut regression

`check-recording.py BEFORE.mp4 AFTER.mp4` decodes each captured frame with ffmpeg and
counts dark foreground pixels inside a normalized 360 × 808 viewport. It is for the light
Feed on the blue test wallpaper. Keep the device, wallpaper, text size, contents, and
system-bar exclusion band unchanged. Run separately on the old failing control and on
the new build. The previous failing cut must produce a non-empty `missing` list.
A row with under 25 pixels below luma 90 needs manual inspection. The program exits 1
when such a row is present. Check the first position, glyphs, motion path, actual action
and adjacent expanded rows by eye as well. Other themes and covering dialogs invalidate
this heuristic. A clean recording cannot rule out dropped capture frames, prove Photon,
or certify input availability.

For a local developer run, watch Metro's `update` events, register the exact same entry
as the debug client and save the module paths, additions and deletions. Capture
`adb -s "$SERIAL" logcat --pid="$PID" -s TakuSurfaceBroker:I ReactNativeJS:I HotBundle:I`.
Change a component-only module (for example `src/minusone/Today.tsx`) outside the
application root. Keep an adjacent item expanded. Assert exactly one module per update,
a stable runtime and `motion preDraw reload=false`. Verify the new functionality, revert
the source and compare the restored pixels below the system bar.

For a signed run use the corresponding release APK and both matching kits. Disconnect
Metro. Use the documented `liveui/read`, digest-checked `write`, checked `apply`,
`history` and `undo`. Record both the reported overlay and the native host log.
`reload=true` is expected for a signed release. Verify `same-window Feed committed`
and a stable Feed record digest. A stable process ID alone cannot identify a JS runtime.

## Installed capability regression

Use a disposable, offline emulator with the new single Home enabled, no active selection or sheet,
and developer trust material installed. The fixture creates a new signed capability in that clone.
It never accepts physical serials. It leaves its test versions in the clone, which you can discard
after the run. It does not change the permission center or reset any slot manager.

Run from the repository root. Supply the actual emulator serial and a fresh output path.

```sh
python3 system/agent-app/modules/taku-agent/tests/region/verify-capabilities.py emulator-5692 /tmp/region-measurements.json
```

The default 20 changes alternate two implementations of one module. The test checks the drawing,
state, process, mounted instance, stale update rejection, a detached tool call and visibility on
return. Use the device monotonic timestamps to diagnose preparation and settled frame latency.
These figures cannot establish physical presentation, a whole-phone speedup, or the Pixel 9 gate.
