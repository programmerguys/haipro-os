# Single Home on this phone

Read the active mode before choosing a destination. Run in the authorized phone shell.

```sh
home_call() { content call --uri content://org.agentos.agent.home --method "$1" --arg "$2"; }
home_call status '{}'
home_call list '{}'
home_call search '{"query":""}'
```

Read JSON from `Bundle.result`. Check `ok`, then `result` or the failure `code`. Root, system, shell
and trusted platform components have direct access. Other apps require an explicit `taku.root` grant
in the App Permission Center. Do not change permissions to perform a test.

## Choose the smallest change

- In `single` (default after setup), there is one Home, at most one foreground item, and no side
  pages. Tap the time for the calendar. Swipe up on empty space or tap Search to find an app or
  item. The middle button resumes the system conversation. Saved (留下的事) reopens an item,
  shows updates and leads to Completed and Home preferences. Keep these three entries stable.
- A user selection wins. With suggestions on, Home keeps an eligible current item. Otherwise
  it considers Feed items expiring within the hour, eligible personal tools, then legacy `home`.
  Personal tool priority includes a bounded local preference from deliberate UI selections and
  collapses. Completed or suppressed items stay out. A quiet desktop is valid.
- For each independent tool use [region allocate](regions.md) to obtain a new `cap.<slug>`.
  Open it on Home first. An installed personal tool can also continue in chat. Follow-ups stay
  on the same target. Original `home`, `feed` and `feed.end` tools remain available in Saved.
  The original `chat` program can be restored above the main composer.
- In `classic`, the existing launcher layout and Feed navigation apply. A mode change preserves
  those pages and the single Home preferences. Switch modes only at the owner's request.
  A missing provider on an older build means this contract is unavailable. Inspect the installed
  region guide and targets before choosing a supported route.

## Inspect and operate

Use the listed methods with `home_call`. Serialize actual arguments with a JSON writer.
Copy the exact `id` or app `key` from the result. A Home item ID, a Feed `cardId`, a region
`target` and an app key belong to different interfaces.

| Method | JSON body | Effect or return value |
| --- | --- | --- |
| `status` | `{}` | `mode`, `revision`, preferences, shortcut and recent keys, saved/suppressed/completed IDs, explicit `focus`, resolved `current`, temporary `reserved` target, `foreground`, `sheet`, `query`, `targets`, `available`, `recentTools` (up to 64 recently chosen personal references), ordered `eligible` candidates, local `affinity` by item ID |
| `list` | `{}` | `kept`, `updates`, `completed`, `tools`. Each row has `id,kind,title,detail,target,cardId`. Expired or removed source items are unavailable. |
| `search` | `{"query":"…"}` | `appsReady`, visible `apps` with key and label, matching `items` with ID and title. Check readiness before treating an empty app list as final. Search covers labels, package names and item metadata. Completed items are in history. No document, contact or message body search. |
| `open` | `{"destination":"search","query":"…"}` | Bring Home forward. Destinations are `home` (default, closes sheet), `search`, `kept`, `calendar`, `options`, `history`. Queries for open/search are truncated to 256 characters. |
| `select` | `{"id":"…"}` | Open a listed item or calendar. Explicitly selecting a completed item restores it. Do this only when asked. |
| `collapse` | `{"id":"…"}` | Supply the observed `current` ID to guard against a focus change. Suppresses automatic refocusing of that item. No program removal or business action. |
| `keep` | `{"id":"…","enabled":true}` | Save a Feed item or remove the saved reference with `false`. A publisher pin may still make it appear in Saved. |
| `finish` | `{"id":"…"}` | Archive a Home item. This affects Home only. Never infer that an external task finished. |
| `shortcut` | `{"key":"…","pinned":true}` | Pin a visible app, up to four, or unpin with `false`. Equivalent to long-pressing a search result or shortcut. |
| `launchVisible` | `{"key":"…"}` | Launch a currently visible app for an explicit request. Check foreground separately. The launch updates recent use. |
| `resetAffinity` | `{}` | Clear only learned preference scores, as in Home preferences. |
| `suggestions` | `{"enabled":false}` | Toggle automatic focus and learning from UI choices. Manual choices still work. Existing scores remain stored. |
| `wallpaper` | `{"value":"lake"}` | Time-dependent lake scenes or `original` for the previous desktop image. |
| `mode` | `{"value":"classic"}` | Return to the classic launcher. Use `{"value":"single"}` to return to single Home. |

For edits to stored preferences or items, pass the latest numeric Home `revision` as an optional guard.
`launchVisible` checks app availability directly. `open` and calendar
navigation only request presentation. Check status and the real view afterward. The Home revision
does not version Feed content or region code. For regions, use that target's own `base` and
`verify`. A selected or reserved target alone cannot prove that the user saw a change.

Saved can also show pinned Panel links and running workspaces. They have separate owners. To inspect
Panel links use `content call --uri content://org.agentos.assistant.open-access --method panels/list --arg '{"limit":50}'`
and `panels/get` with the real `panelId`. Home checks the original conversation before opening it.
Do not infer deletion from a missing link, locked screen or an empty Home list.

## Failures

Refresh status and lists after `STALE_HOME`, `NO_FOCUS`, `ITEM_NOT_FOUND` or `APP_NOT_FOUND`.
Check the foreground after `MAIN_BUSY` or `LAUNCH_FAILED`. Do not repeat a changed action automatically. `CLASSIC_HOME` blocks single Home navigation,
selection, keeping and finishing. `NOT_A_FEED_ITEM`, `INVALID_ITEM`, `NO_APP` and `SHORTCUT_LIMIT`
require a different item or explicit owner choice. Check the request for `BAD_DESTINATION`,
`INVALID_MODE`, `INVALID_WALLPAPER`, `INVALID_ARGUMENT` or `UNKNOWN_METHOD`. Report
`NOT_READY` and `PERMISSION_DENIED` without bypassing the provider.
