# Dev8 主机对照记录

使用同一个[本地推理程序](../../../../../flavors/haipro/liveos/inference/README.md)与 8,192 上下文、五线程、贪心采样。测试问题是 Dev7 的公开回调修复请求和一个独立生成的传感器读数题。模型各自生成两份候选。仅使用静态检查，没有执行、部署或激活任何候选。这里的时间只用于诊断，不能当作手机性能结论。

[旧权重](https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/tree/a06e946bb6b655725eafa393f4a9745d460374c9)与[新权重](https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/tree/e87f176479d0855a907a41277aca2f8ee7a09523)均为 Q4_K_M。文件名和实际 SHA-256 见 `static.json`。新候选采用 [Qwen3.5 模板](https://huggingface.co/Qwen/Qwen3.5-4B/blob/main/chat_template.jinja)的非思考生成前缀。未经确认的二进制或权重不应参与复验。本包不含模型文件。

从仓库根目录复验时，先按 `compare.py` 列出的本地相对路径准备已经校验的模型与推理程序，按[检查器说明](../../../../../flavors/haipro/liveos/typecheck/README.md)离线构建主机版检查器，并准备已装好依赖的 Agent 工程。运行下列命令会在 `out/dev8/evaluation` 生成新的结果，保留原始记录。

```sh
p=evidence/live-os/autonomy/dev8/model
mkdir -p out/dev8/evaluation out/dev7
cp "$p"/callback.jsonl out/dev7/input.jsonl
python3 -B "$p/compare.py"
python3 -B "$p/check.py"
node "$p/sensor.cjs" >out/dev8/evaluation/sensor.json
python3 -B "$p/cache.py"
```

`generations.json` 包含两组离线原始输出。`static.json` 为单文件诊断与原题的完整工程检查。`sensor.json` 是合成题的严格类型检查。`cache.json` 是另一个固定输出为 X 的微实验，分别观察首次请求、连续追加、原文重复和分叉。不同模型的分词长度本就不同，不能把这些数字换算为整体加速倍数。
