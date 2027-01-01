---
name: taku-system-ai-settings
description: Inspect and update Taku AI scene models (Gemini through agy) and Taku Audio voice settings through their shared Android owners.
---

# Taku AI model settings

Every Taku AI feature runs on Gemini: the Broker runs the Antigravity CLI (`agy acp`) itself with
the user's Gemini subscription. The default model is `gemini-4-neon`. There is no other model
service, API key or routing layer to configure.

The Expo `/system-ai` page and Android content calls use the same backend settings owners.
Direct sections are `/system-ai?section=connection` (the main assistant's Gemini model) and
`/system-ai?section=account` (the Gemini sign-in). The background workspace entry opens `/workspaces`.

```sh
content call --uri content://org.agentos.assistant.open-access --method readSystemAi --arg '{}'
content call --uri content://org.agentos.assistant.open-access --method bindSystemAiModel --arg '{"scene":"memory.text","model":"gemini-4-neon"}'
content call --uri content://org.agentos.assistant.open-access --method bindSystemAiModel --arg '{"scene":"memory.text","model":""}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"setApp","app":"ime","enabled":false}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"readConnection"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"selectConnection","mode":"agy_acp","model":"gemini-4-neon"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"readJev"}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"setJev","enabled":false}'
content call --uri content://org.agentos.assistant.open-access --method manageSystemAi --arg '{"operation":"openFeature","feature":"audio"}'
```

`readSystemAi` returns `enabled`, `assistScreenshotsEnabled`, `apps`, `usage`,
`audioAvailable`, `connected`, `jevEnabled`, `models`, `scenes`, and `defaultModel`.
`apps` contains `{id,name,enabled}` for each registered consumer. `connected` reports whether
agy is signed in and ready. `models` is the Gemini catalog as
`{id,name,kind:"generation",imageInput,textInput}`. `scenes` maps a scene id to its own Gemini
model id; a scene that is absent (or `""`) follows `defaultModel`, the main assistant's model.
`usage` contains `{consumer,model,at,elapsedMs,status,code}` for retained system AI calls.
`at` is epoch milliseconds. Requests, responses, images, and credentials are absent.
`audioAvailable` reports whether the Audio Engine service resolves, not whether
every voice model is ready.

`bindSystemAiModel` takes exactly `{scene, model}`. `scene` matches `[A-Za-z0-9_.-]{1,128}`;
`model` is a Gemini model id from `readSystemAi.models` (at most 128 characters), or `""` to make
the scene follow the assistant's model again. A model missing from a non-empty catalog fails with
`MODEL_UNAVAILABLE`; a malformed scene or model fails with `INVALID_SELECTION`. The result is
`{undo:{kind:"binding",scene,before,after}}`. `setSystemAi {enabled}` switches the master switch
and returns `{undo:{kind:"enabled",before,after}}`. `restoreSystemAi {undo}` applies such a
receipt back and fails with `SETTINGS_CHANGED` if the value moved since, or `INVALID_UNDO`.

`manageSystemAi` accepts exactly the fields for one operation.

| Operation | Required fields besides `operation` | Result |
| --- | --- | --- |
| `setApp` | `app` from `readSystemAi.apps[].id`, boolean `enabled` | `{app,enabled}`. Uses the system AI broker's existing app policy; an unknown app returns `APP_NOT_FOUND`. |
| `readConnection` | None. | The Broker's model connection: `{mode:"agy_acp",model,agy}`. `agy` reports `installed`, `state`, `signIn`, the Gemini model options and the `defaultModel`. Reconciles composer options with the selected model. |
| `selectConnection` | `mode` (must be `agy_acp`), `model` (non-empty Gemini id) | The selected connection `{mode:"agy_acp",model}`. Any other mode or an empty model returns `INVALID_CONNECTION`. The Broker rejects switching while tasks run or remain queued. |
| `readComposerScreenshots` | None. | `{enabled,invocationScreenshotPending}` for the chat composer's "include screenshot" switch. |
| `setComposerScreenshots` | Boolean `enabled` | Same shape as `readComposerScreenshots`. A failed save returns `SETTINGS_WRITE_FAILED`. |
| `setAssistScreenshots` | Boolean `enabled` | `{enabled}`. Updates Android `Settings.Secure` key `assist_screenshot_enabled` for the current user. `readSystemAi` returns `assistScreenshotsEnabled`. |
| `readJev` | None. | The Gemini decision catalog with `models`, `selected` (the `jev` scene's model), and `enabled`. Moves a legacy saved decision model into the `jev` scene first. |
| `setJev` | Boolean `enabled` | `{enabled}`. Enabling requires the `jev` scene's model to remain in the Gemini catalog (`JEV_MODEL_UNAVAILABLE`). |
| `testJev` | None. | `{connected:true}` after a synthetic Gemini text test completes. This consumes model quota and is not idempotent. It captures no screen. |
| `openFeature` | `feature` equal to `audio`, `ime`, or `memory` | Opens the owning app's existing settings entry. Returns an empty object after Android accepts the launch; a missing app returns `FEATURE_UNAVAILABLE`. |

The Gemini sign-in itself (status, Google sign-in page, one-time code, model choice) is read and
driven through the `accounts/agy*` methods in the installed open-access guide. `manageSystemAi`
does not accept secrets.

Unknown fields, wrong JSON types, missing values, and control characters fail
before a mutation. Strings are at most 512 characters. Errors include
`INVALID_ARGUMENT`, `INVALID_CONNECTION`, `APP_NOT_FOUND`, `INVALID_FEATURE`,
`FEATURE_UNAVAILABLE`, and `UNSUPPORTED_OPERATION`, plus the owning service's
validation errors (`AGY_NOT_INSTALLED`, `AGY_SIGN_IN_REQUIRED` and other `AGY_*` codes when
Gemini is unavailable). Public calls also retain the runtime's user and unlock checks.
After a failed or interrupted write, read the current state before retrying.
Setting the same app, scene or Jev value converges to the same preference. Opening a
feature or testing a connection performs the action on each call.

Scene models reside in the single `Settings.Global` value `taku_system_ai_config`:

```sh
settings get global taku_system_ai_config
```

Its shape is `{"version":2,"scenes":{"<scene>":"<gemini model id>"},"updated_at":…,"updated_by":…}`.
Common scenes are `assistant`, `jev`, `memory.text`, `ime.text`, `ime.vision`, `screen`,
`agent-ui.text`, `org.agentos.audio.text`, `org.agentos.notebook.filing`, and other app-specific
scenes. An image role without its own scene uses `screen`'s model. Values written by older builds
that are not Gemini model ids are ignored, so that scene follows the assistant's model.
Prefer `bindSystemAiModel`: a direct `settings put global taku_system_ai_config 'JSON'` replaces
the entire object and requires Android Settings permission. Preserve unrelated scenes and avoid
concurrent writes; the Settings provider does not offer compare-and-swap. Never place credentials
in Global Settings.

## Chat appearance

Taku AI settings → **Chat appearance** chooses the chat assistant's background: **Dark** (the
default, Figma 300:661: 92 % black over a moderate blur of what lies behind the chat) or **Light**
(a 24 % white tint over a stronger blur, dark text). It applies to the chat, its Taku Home page and
the window behind them, at once and for the current Android user. The GUI and Agents share one
value, `Settings.Secure` `taku_chat_appearance`:

```sh
settings get secure taku_chat_appearance          # dark | light; null (never set) reads as dark
settings put secure taku_chat_appearance light    # the open chat switches at once
settings put secure taku_chat_appearance dark
settings delete secure taku_chat_appearance       # back to the default, dark
```

Any other value reads as `dark`. The settings page writes the same key; if Android refuses the
write it says so and keeps the previous appearance. Where the device cannot blur (battery saver, no
GPU blur) the window shows an opaque fallback instead: `#121212` for Dark, `#E3E3E3` for Light.


## Taku Audio settings

Open `org.agentos.audio/.AudioHomeActivity` for the Taku Audio app. It owns the
voice switch, Live Talk provider and keys, default fal translation model,
local reading preferences, and links to video translation, call translation,
and audio status. Opening it starts no recording or inference. Gemini models
and global AI remain in Taku AI.

Use the same root settings owner as the Audio GUI through standard device-local
content calls. No assistant permission or private socket access is needed.

The provider is exported without a caller permission. Any installed device-local
app can use these settings commands, including replacing or removing a fal or
Gemini key, selecting the Live Talk provider, and changing voice policy. Public
reads return only masked key status. The runtime credential channel stays private.

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"setAudioEnabled","enabled":false}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureReading","language":"en-US","voiceId":"en-US-local-0","speed":1.0}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"resetReading","language":"en-US"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureDictation","scope":"assistant-entry","primaryProfileId":"zipformer","fallbackProfileId":null,"language":"system"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"resetDictation","scope":"assistant-entry"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectLiveProvider","profileId":"gemini-live"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLive","model":"gemini-live-1","voice":"Zephyr","proactive":true,"clearSpeech":true}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveLiveKey","key":"GEMINI_API_KEY"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"saveFishKey","key":"FISH_API_KEY"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureFish","model":"s2-pro","voiceId":"NEIGHBOUR"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeLiveKey"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"removeFalKey"}'
```

Each `arg` is a JSON object with exactly the fields for its action.

| Action | Required fields besides `action` |
| --- | --- |
| `read` | None. |
| `saveFalKey` | `key`, one string containing a complete fal API Key. |
| `removeFalKey` | None. |
| `selectFalModel` | `model`, a string ID from the latest returned `fal.models`. |
| `selectLiveProvider` | `profileId`, either `fal-grok` or `gemini-live`. |
| `configureLive` | At least one optional field: `model` (`[A-Za-z0-9._-]{1,64}`, leading `models/` stripped), `voice` (`""` or `[A-Za-z]{2,32}`), `proactive` (boolean), `clearSpeech` (boolean). |
| `saveLiveKey` | `key`, one string containing a Google Gemini API key. |
| `removeLiveKey` | None. Removes only the Gemini key. |
| `saveFishKey` | `key`, one string containing a Fish Audio API key (trusted callers only). |
| `removeFishKey` | None. Removes only the Fish Audio key (trusted callers only). |
| `configureFish` | At least one optional field: `model` (default `s2-pro`, `[A-Za-z0-9._-]{1,64}`), `voiceId` (enum code like `NEIGHBOUR` or Fish `reference_id`, default `faccba1a8ac54016bcfc02761285e67f` 「温柔邻家」). |
| `setAudioEnabled` | `enabled`, a JSON boolean. |
| `configureReading` | `language`, `voiceId`, and `speed`. |
| `resetReading` | `language`. |
| `configureDictation` | `scope:"assistant-entry"`, `primaryProfileId`, `fallbackProfileId`, and `language`. |
| `resetDictation` | `scope:"assistant-entry"`. |

The shared root validator accepts `zh-CN` and `en-US`. It accepts `voiceId` as
the language followed by `-local-` and one to three digits. The GUI offers its
narrower shipped VoiceCatalog choices. Use a voice available on that page.
`speed` is a finite JSON number from 0.5 through 2.0. Reset removes only the
selected language's override. Missing fields, extra fields, unknown actions,
wrong JSON types, invalid voices, and invalid values fail before any write.
The API cannot select arbitrary operations, providers, files, or runtime sessions.

`Bundle.result` contains `{ok:true,result:Snapshot}` on success. The snapshot has
`enabled`, `audioEnabled`, `systemRevision`, `audioRevision`, `reading`, `fal`, `live`,
and `dictation`.
`reading` maps language IDs to `{voiceId,speed}`. `fal` contains `configured`,
`masked`, `model`, `models` with `{id,name}` entries, `realtimeAvailable:false`, and
`error`, which is null, `KEY_UNREADABLE`, or `MODEL_UNREADABLE`. `masked` is null
when no readable key exists. Both key setters trim whitespace at the ends,
require 1 through 4096 characters, and reject internal whitespace, control
characters, and commas. Reading or saving settings makes no provider validation
call and does not require a model catalog refresh. Key replacement
and removal retain the selected model. Model selection requires a readable fal key.

`live.profileId` is the selected Live Talk provider. The default is `gemini-live` (Google Gemini Live). The other profile is `fal-grok` (Grok Voice via fal).
`live.gemini` reports `configured`, `masked`, `error`, `model` (default `gemini-live-1`), `voice` (default `Zephyr`), `proactive` (default `true`), `clearSpeech` (default `true`), `models`, and `voices`. `masked` is null without a readable key. `error` is null or `KEY_UNREADABLE`.
`live.configured` reports whether the selected provider has a saved, readable key.
The Audio Engine checks provider authorization and applies voice policy at session open.

### External wearable Live Engine (`live/external-*`, `TAKU_LIVE_IO_V1`)

External wearable adapters (such as Visor in `HAIPRO_OS` mode) attach to the unified Gemini Live engine inside `org.agentos.audio` without touching phone microphone/speaker/AEC or holding the Gemini API key. All `live/external-*` methods require a trusted caller (UID 0 / 1000 / 2000 or platform signature) or the `taku.root` scope in App Permission Center.

| Method | Arguments | Result |
| --- | --- | --- |
| `live/external-status` | `{}` (non-audited probe) | `{available, enabled, audioEnabled, configured, model, voice, proactive, clearSpeech, active, ...}` (never returns keys). |
| `live/external-open` | `{"source"?,"userReply"?,"extraContext"?,"archive"? (default true),"consumeAlert"? (default true),"model"?,"voice"?,"proactive"?,"clearSpeech"?}` | Fetches `glasses/context`, starts a foreground media-playback Live session, and returns `{protocol:"TAKU_LIVE_IO_V1", sessionId, port, token, provider, model, voice, proactive, clearSpeech, alertAttached}`. |
| `live/external-inject` | `{"text","sessionId"?}` | Injects text into the active external Live session; returns `{injected, sessionId\|reason}`. |
| `live/external-close` | `{"sessionId"?}` | Closes the session cleanly (archiving keyframes + Single Chat summary bubble if `archive:true` and ≥1 turn occurred); returns `{closed}`. |

Loopback TCP protocol `TAKU_LIVE_IO_V1` binds `127.0.0.1:<port>` for one peer using framing `[1B type][4B BE length][payload]`. Client sends `0x01 AUTH` (64-char hex token), `0x10 PCM_UP` (16 kHz mono PCM16LE), `0x11 JPEG_FRAME` (`1B source [1=camera,2=screen]` + JPEG ≤ 256 KB), `0x12 CONTROL_JSON` (`inject_text`, `mute`, `end`). Engine sends `0x02 AUTH_OK` (JSON metadata), `0x20 PCM_DOWN` (`4B BE turnSeq` + 24 kHz mono PCM16LE), `0x21 TURN_END` (`4B BE turnSeq`), `0x22 INTERRUPT` (`4B BE turnSeq`), `0x23 EVENT_JSON` (`ready`, `input`, `output`, `tool`, `speech`, `error`, `closed`).

### Fish Audio streaming TTS (`tts/external-*`, `/tts-stream/<token>`)

The settings snapshot includes a `fish` object (`configured`, `masked`, `error`, `model`, `voiceId`, `voiceLabel`, `voices`), defaulting to `model: "s2-pro"` and `voiceId: "faccba1a8ac54016bcfc02761285e67f"` (`NEIGHBOUR`, 「温柔邻家」). The Fish Audio key stays inside the root credential store (`fish-audio.json`) and is never returned to external apps. Wearable adapters (such as Visor) consume 24 kHz mono PCM16LE over `ContentProvider.openFile` (trusted callers or `taku.root` scope):

| Method / URI | Arguments | Result |
| --- | --- | --- |
| `tts/external-status` | `{}` (non-audited probe) | `{available, enabled, audioEnabled, configured, model, voiceId, voiceLabel}`. |
| `tts/external-stream` | `{"text" (1–4096 chars),"voice"?|"voiceId"?,"model"?}` | Opens `POST https://api.fish.audio/v1/tts` (`format: "pcm"`, `sample_rate: 24000`, `latency: "low"`), waits for the first PCM chunk (8 s TTFB watchdog), and returns `{provider:"fish-audio", model, voiceId, sampleRate:24000, channels:1, encoding:"pcm_16le", streamUri}`. Errors: `PROVIDER_NOT_CONFIGURED`, `POLICY_REVOKED`, `TTS_HTTP_<code>`, `TTS_EMPTY`, `TTS_FAILED`. |
| `openFile` `streamUri` (`"r"`) | One-time `content://org.agentos.audio.open-access/tts-stream/<token>` (same caller UID, 15 s TTL) | Returns a reliable read pipe of 16-bit-aligned 24 kHz mono PCM. Closing the pipe immediately cancels the upstream Fish request. |

You can select either provider before saving its key. The selection applies to
the next Live Talk open, including reconnect. Live Talk has no automatic provider
fallback. Grok uses the fal key shared by translation and cloud dictation.
`fal.model` applies to translation. Removing a key ends sessions that depend
on that key. Saving and removing keys preserve the Live Talk provider selection.

`dictation.assistant-entry` contains the saved desktop recognition preference and
its Engine-derived status. `primaryProfileId` is `zipformer` or `fal-whisper`.
`fallbackProfileId` must be present and is null or the other profile. `language`
is `system`, `zh-CN`, or `en-US`. A cloud primary or fallback requires an existing
readable fal Key. These commands make no online authentication or inference call.
Defaults are local Zipformer, system language, and no fallback. Reset removes
only this scope and preserves keys, reading and translation settings.

The view also returns `resolvedLanguage`, `isDefault`, `error`, and `backends`.
Backend rows report static availability, `unavailableReasons`, supported
languages, `processing`, `maxCaptureMs`, and `drainTimeoutMs`. A missing scope
uses defaults without saving or advancing the revision. Malformed settings
report `SETTINGS_UNREADABLE` instead of pretending to be defaults. An unsupported
system language reports `UNSUPPORTED_LANGUAGE`; the Taku Audio app locale does
not choose the recognition language.

The desktop hold gesture, desktop microphone, and Live Talk use this scope.
The full-chat microphone reads the saved language from this scope and uses local Zipformer.
An active recording keeps its selected settings. The next recording uses the
latest preference. Static fallback may select the saved alternate once before
capture for missing local models, unsupported backend language, or an absent
fal credential. It never bypasses voice policy, permissions or resource use,
and never replays a failed recording. A cloud fallback can upload audio even
when the primary is local. Read the actual session `profileId` and `processing`.

Whisper dictation sends audio to fal temporary storage and source transcription.
During capture it transcribes successive audio ranges and publishes replaceable
text previews. Stopping capture runs one full-recording transcription that
replaces the preview, including an empty final result. This uses fal Whisper's
file interface, so preview updates depend on completed provider requests.
Preview audio is processed once and the final request processes it again.
It does not translate, play speech, or require a configured text model. Its
capture limit is 60000 ms and finalization limit is 100000 ms. Local dictation
keeps its 5000 ms Engine finalization bound. These are resource limits, not
recognition latency or quality claims. The translation model picker remains
independent of the desktop recognition preference.

`audio.session.open` and `audio.capabilities` accept
`{"settingsScope":"assistant-entry"}` for DICTATION. Omitted purpose means
DICTATION. The scope cannot be combined with another purpose, explicit
`language`, or `profileId`. An unscoped request keeps its existing defaults.
Scoped open results, status and events expose `settingsRevision`,
`requestedProfileId`, actual `profileId`, `language`, `processing`, `fallbackUsed`,
`fallbackReason`, and the capture and drain limits. `drainDeadlineMonotonicMs`
uses the device's elapsed-realtime clock. Global capability defaults retain
their existing meaning; use the scoped backend rows or opened session facts.

`enabled` is the global system AI state and is read-only here. `audioEnabled` is
the voice policy switch backed by `taku_ai_audio_enabled` in Settings.Global.
Turning voice or global AI off revokes managed voice sessions and refuses new
ones. A globally paused system can retain `audioEnabled:true`.

Failures contain `{ok:false,code,message}`. Codes include `INVALID_ARGUMENT`,
`UNSUPPORTED_OPERATION`, `PROVIDER_NOT_CONFIGURED`, `SETTINGS_UNREADABLE`,
`SETTINGS_NOT_SAVED`, and `CONFIG_UNAVAILABLE`. A failed or interrupted save can have an unknown outcome.
Read the current state before trying a mutation again. Report the failure and
keep the last observed state separate from a confirmed save.

Keys stay in the existing private root credential store. Prefer Taku Audio's
password field for real keys. Never request a real key in conversation or put it
in task files, saved commands, logs, Intents, or Global Settings. `saveFalKey`
accepts one trimmed key of at most 4096 characters, with no whitespace, control
characters, or commas inside it. Only a masked summary can be returned. The
private engine credential getter, runtime read and subscription, translation
operations, and inference are not public settings actions.

The text translation scene remains `org.agentos.audio.text` in the `scenes`
object of `taku_system_ai_config`. An unbound scene follows the assistant's Gemini
model. A binding change during a session requires restarting that
session. This route is separate from the fal default model.

Check installation with `pm list packages org.agentos.audio`. The desktop
requires Audio Engine for recognition and reports an unavailable Engine instead
of accepting injected transcripts. Manual text entry remains available. Older
native assistant inputs retain their separate platform-recognizer behavior.
Audio features require the separate package and their corresponding resources.


ROM audio delivery can be inspected without starting recording:

```sh
pm path org.agentos.audio
cat /system_ext/etc/taku-audio/models/manifest.json
```

For protocol calls, prefer the host CLI: `node sdk/cli/taku.mjs call audio.capabilities --transport adb --serial SERIAL --params '{"purpose":"SPEAK","language":"en-US"}'`.
It uses the same engine state as Taku Audio's audio status page. The manifest lists bundled
file paths, sizes and hashes; resources are read-only, not a writable setting.
Local recognition/reading requires bundled models, while cloud translation
also requires user-configured credentials and a model scene. Availability
reasons are returned by `audio.capabilities`; installed APK alone does not
establish readiness. CLI recording/playback requires the visible
`org.agentos.audio/.AudioHostActivity` (`HOST_REQUIRED` otherwise); denied
microphone access reports `PERMISSION_DENIED`, and disabled/unavailable policy
reports `POLICY_DISABLED`. Do not replace model files through an Agent action;
model upgrades are sealed ROM/component releases. GUI reading preferences and
voice enablement use the shared Audio settings endpoint above.
