# Fusion entries: text menu and share sheet (`fusion/entry/*`, FM-4)

Two ways into Taku from any app, both started only by the user:

- **Text menu 「Taku」** (`ACTION_PROCESS_TEXT`). After selecting text, the system menu (or its ⋮) offers Taku. A
  42 dp black bar appears on the right edge: 收藏 (save the text), 翻译 (translate it in place, on a card at the top),
  问 Taku (open the input bar with the text as this message's quote). Nothing runs until the user taps a button; the
  bar closes on a tap elsewhere, Back, or 8 seconds of nothing. The selection is never rewritten. Apps that draw
  their own text menu (WeChat chat bubbles) do not show Taku.
- **Share sheet 「Taku」** (`ACTION_SEND` / `SEND_MULTIPLE`: text, links, images, PDFs, any file; at most 10 files of
  ≤ 25 MB each). A half-height card shows a preview, one line 「要它做什么（可不填）」 and the destinations 收藏,
  问 Taku and (only when a Mac is ready) 交给 Mac. Closing the card does nothing; it is not a save.

The user stays in the app they were in throughout.

## Agent parity

- `fusion/entry/oneshot` (broker action; `content call --uri content://org.agentos.assistant.open-access --method <action> --arg '<json>'`): `{kind: "translate" | "explain", text ≤ 8000, prompt?, requestId?}`
  → `{kind, requestId, result, chars}`. One model call that belongs to no conversation and keeps nothing.
  `{kind: "cancel", requestId}` ends a running call (`ENTRY_CANCELLED` for its caller). At most two run at once
  (`ENTRY_BUSY`); `ENTRY_MODEL_UNAVAILABLE`, `ENTRY_ONESHOT_TIMEOUT`, `ENTRY_ONESHOT_FAILED` otherwise.
- `content://org.agentos.agent.home-assistant`, `fusion/state` → `entry`: `{processText, share, open}`. The two
  booleans are whether the system offers each entry right now; `open` is the bar, translation card or share card the
  user has open (`surface`, its source app, sizes; never more of the user's text than the card shows), or null.
- `fusion/act` with `part: "entry"`:
  - `action: "apply"` re-applies the policy now (`fusion.entry.params` `processText`, `share`).
  - `action: "dismiss"` closes the open surface; nothing is saved.
  - On the bar: `save`, `translate`, `ask`; on its translation card: `copy`, `saveTranslation`, `expand`.
  - On the share card: `action: "destination"`, `to: "saved" | "ask" | "mac"`, optional `note`.
  `NOT_OPEN` when nothing is open.
- Saved items: `references/saved.md`.

## Rules

- Act on an open bar or card only when the user asked for that action; never pick a destination for them.
- Turning an entry off is policy: push `fusion.entry.params` with `processText` or `share` false (Live Policy Bus);
  the component is disabled within seconds and the system menus stop offering Taku.
- 交给 Mac exists only while the snapshot's `fleet.ready` is true (FM-6B).
