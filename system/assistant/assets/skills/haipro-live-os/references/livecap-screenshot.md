# LiveOS · 带来源的截图引用

对象来自当前主用户在 Taku Notebook 保存的截图。引用能力只生成一份供查看和选择的文字草稿。不会读取原图字节、授予图片权限、自动插入、发送或修改 Notebook。用户切换、来源状态变化或删除后，都要重新读取来源。

## 入口与可用性

在 Live Lab 选择「LiveOS · 截图带来源引用」→「选择 Notebook 截图」。打开 Live Lab 本身不会读取收藏。可在此添加、启用或停用引用能力，翻页选择已核实的来源，查看并长按选择草稿。没有可用来源时保留真实状态。

Agent 使用与 GUI 相同的 Broker。先用 `livecap/describe` 和 `livecap/status` 确定操作可用、当前根版本及 `active["screenshot.cite"]` 是否存在。读取时检查提供程序外层和业务结果内层的 `ok`。以下只读调用在设备 shell 执行。返回过大时按 [总说明](../SKILL.md) 的 resultUri 规则读取。

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method livecap/describe
content call --uri "$D" --method livecap/status
content call --uri "$D" --method livecap/list --arg '{"type":"screenshot","offset":0,"limit":5}'
```

- 列表的 `offset` 从 0 开始，`limit` 为 1 到 50。按 `hasMore` 翻页，选择以引用 ID 为准，不能依据列表行号。
- `livecap/resolve` 接受 `{"type":"screenshot","objectRef":"<列表中的 objectRef>"}`，或 `{"type":"screenshot","selector":{"source":"notebook","entryId":"<Notebook 条目 ID>"}}`。
- 对象字段为 `type, source, entryId, objectRef, sourceRev, title, capturedAt, sourceResolution, citable, sourceUrl`。要求 `sourceResolution=linked` 且 `citable=true`。只使用该条目已核验的链接。不得把图片 URI、模型猜出的地址或其他条目的来源当成原帖。

## 安装或启用

用户要求添加能力时，若当前根没有该能力，按 [livecap 约定](livecap.md) 规划并应用以下定义。将它作为 `livecap/plan` 的 `definition`，另带 `scope:"type"`、当前 `expectedRootRev` 和唯一 `requestId`。

```json
{
  "schema": "haipro.live-capability/1",
  "abi": 1,
  "capId": "screenshot.cite",
  "targets": {"type": "screenshot", "arity": 1},
  "steps": [{"id": "view", "kind": "project", "show": "citation"}]
}
```

`livecap/preview` 使用返回的 `planId, planDigest`。应用用 `livecap/apply` 加上新 `requestId` 和相同 `expectedRootRev`。已有定义可用 `livecap/enable` 或 `livecap/disable`，传 `capId, expectedRootRev, requestId`。读取新版本，确认目标类型是 screenshot 且已启用。不要覆盖其他类型的同名能力。

## 生成引用

将下例三个占位符分别换成当前能力版本、真实目标和该目标的版本。每次 invoke 都重新读取 Notebook 的单一条目。

```sh
content call --uri "$D" --method livecap/invoke --arg '{"capId":"screenshot.cite","revId":"<revId>","targets":[{"objectRef":"<objectRef>","sourceRev":"<sourceRev>"}]}'
```

返回 `draft:{text,title,sourceUrl}`、`objectRef`、`sourceRev`、`inserted:false`、`sent:false`。不要告诉用户已发送或插入。历史仅保留能力定义，引用正文和链接不写入能力版本。

| 错误码 | 处理 |
|---|---|
| `INVALID_PAGE`、`INVALID_OBJECT_REF` | 检查分页整数和来自当前 Notebook 的原始引用 |
| `SOURCE_PENDING` | 来源仍在核验，稍后重读 |
| `SOURCE_NOT_FOUND`、`SOURCE_UNVERIFIED` | 原帖未找到或链接校验失败，不生成草稿 |
| `SOURCE_UNAVAILABLE` | 服务或来源不可用，明确说明尚未读到真实数据 |
| `SOURCE_EXPIRED` | 收藏已删除，请重新选择 |
| `STALE_TARGET` | 内容、标题或来源有变化，重新读取并核实选择 |
| `USER_UNAVAILABLE` | 当前用户不匹配，停止使用之前的对象与草稿 |
| `REV_CONFLICT`、`PLAN_STALE` | 查询当前根和定义，重新规划，不能覆盖后来变更 |
