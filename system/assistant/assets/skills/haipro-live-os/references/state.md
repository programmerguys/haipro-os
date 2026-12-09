# State cells

Not an op family: StateCells has no `haipro` action. It is why a hot change does not lose the owner's place. After
any lane swaps TakuAgent's code (a hot patch, a rollback, an APK update, a crash), the app comes back with the same
conversation open, the same screens and panels, the caret where it was, and Home on the same page.

What is kept (spec/live-state/cells.json): `session/current`, `nav/route` (24 h), `panel/<host>` (10 min),
drafts and scroll positions, `composer/<session>/attachments` and `/focus`, `stream/<session>`, `home/pager` (10 min).

If the owner says the app "forgot where I was" after a change, check the device with the host tool
`haipro live state dump` (needs adb and root) and look at the `liveos/restore` cell: each stage records `restored`,
`absent`, `expired`, `unknown-version` (written by a newer version, kept under `quarantine/`, never deleted) or
`failed`.
