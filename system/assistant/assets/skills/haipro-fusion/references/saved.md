# Fusion saved items (`fusion/saved/*`, FM-4)

What the user keeps from the text menu (收藏) and the share card lives in the broker's Fusion saved store. Notebook
keeps only screenshots and cannot be written from outside, so the store stands beside it; the list merges both.
Every call is the broker action the bar and the card make, called as `content call --uri
content://org.agentos.assistant.open-access --method fusion/saved/… --arg '<json>'`.

## Kinds

`text` (selected or shared words), `link` (an `http(s)` URL, with the words around it), `file`, `image`, `screen`
(a whole screen). List items from Notebook have `kind: "notebook"` and Notebook's own `id`; open those in Notebook.

## Actions

| Action | Arguments | Answer |
| --- | --- | --- |
| `fusion/saved/list` | `query?` (substring of title, note, source, URL, name or the full text; Notebook gets it as is), `kind?` (one kind or `notebook`), `limit` 1–50 (20), `offset` | `{items, offset, limit, hasMore, notebook}`; `notebook` is `ok`, `unavailable`, `timeout` or `skipped` |
| `fusion/saved/get` | `id` | the item; text and links carry the full `text` |
| `fusion/saved/read` | `id`, `offset?`, `maxBytes?` (≤ 196608) | text kinds: `{text}`; files: `{base64, offset, length, size, eof, mime}` |
| `fusion/saved/add` | `kind`, then `text` (text), `url` + optional `text` (link) or `path` (file kinds); optional `title`, `note` (≤ 500 chars), `sourcePackage`, `sourceLabel`, `mime`, `name`, `cut` | `{item, duplicate}` |
| `fusion/saved/delete` | `id` | `{id, deleted: true}` |

An item: `{id, kind, title, savedAt, bytes, sha256, preview?, note?, sourcePackage?, sourceLabel?, url?, mime?, name?, cut?}`.
Ids look like `s-` and 16 hex digits.

## Rules

- Save only what the user asked to keep. Never save on your own initiative, and never delete an item the user did
  not name.
- `path` must be a file TakuAgent staged under its `cache/fusion-share/`; anything else answers
  `SAVED_PATH_INVALID`. Agents save words and links; files arrive through the share card.
- The same content of the same kind is kept once: a second add answers `duplicate: true` and refreshes `savedAt`.
- Limits: 2000 items, 25 MiB each, 512 MiB in all. Over a limit the add is refused (`SAVED_FULL`,
  `SAVED_TOO_LARGE`); nothing old is removed to make room. Tell the user and let them choose what to delete.
- `cut: true` means the text menu kept only the first 8000 characters of a longer selection.

## Errors

`FUSION_ARGUMENT_INVALID`, `SAVED_NOT_FOUND`, `SAVED_PATH_INVALID`, `SAVED_FILE_UNAVAILABLE`, `SAVED_FULL`,
`SAVED_TOO_LARGE`, `SAVED_STORE_FAILED`, and `FUSION_GROUP_UNAVAILABLE` until FM-4's broker group is installed.

From the Mac: `haipro fusion saved list|get|read|add|delete` (`flavors/haipro/fusion/cli/saved.py`).
