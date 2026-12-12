# LiveOS object capabilities

Use the same open-access provider as other LiveOS actions on the unlocked owner profile.
Check support before using a new command. Only use an operation listed as available.

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method livecap/describe
content call --uri "$D" --method livecap/status
content call --uri "$D" --method livecap/receipt --arg '{"requestId":"my-edit-1"}'
```

- `describe` lists the protocol version, method names and availability. `status` reads the active root revision, sequence and count.
- `receipt` takes exactly one of `operationId` and `requestId`. Use the original key after a timeout. The last 256 successful local root transactions retain receipts. `RECEIPT_NOT_FOUND` does not prove a change never happened. Read the current revision before considering a new request.
- Read both the outer provider status and the inner result. An inner `ok:false` has `code`. `LIVE_CAP_NOT_READY` means this broker does not implement that operation. `USER_UNAVAILABLE`, `USER_LOCKED` and `CALLER_SCOPE_UNSUPPORTED` mean this caller or user cannot use the owner store. `STORE_DAMAGED` or `BASE_INCOMPATIBLE` require recovery, do not overwrite the file.
- A committed activation confirms a local root revision. Empty targets and `acceptance:not_applicable` give no evidence that a particular screen was displayed. For source versions and cross-lane changes use `liveui/status` and `evolve/status` separately.
