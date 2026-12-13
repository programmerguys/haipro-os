# On-device inference worker

This experimental CPU worker receives an already formatted prompt on stdin. It has no listening socket, shell, tool dispatcher, account access or automatic history. Its caller owns model selection and verification, the chat template, tool policy, a process deadline and cancellation. Run a separate process per conversation or authorization domain. Do not put prompts in argv or log the input or output pipes.

## Build

The script pins [llama.cpp v1.1.1](https://github.com/ggml-org/llama.cpp/releases/tag/v1.1.1) at [1579b02545274244eb159d204218d8dfab37baf0](https://github.com/ggml-org/llama.cpp/commit/1579b02545274244eb159d204218d8dfab37baf0). It verifies the source archive SHA-256 before extraction, links the core library and C++ runtime statically, and keeps the upstream license notices beside the result. Neither model weights nor credentials are downloaded. The only network input is the source archive. A verified copy at `out/dev2/inference/llama.tar.gz` allows offline builds. The [upstream NDK guidance](https://github.com/ggml-org/llama.cpp/blob/1579b02545274244eb159d204218d8dfab37baf0/docs/android.md) covers the common ARM64 configuration.

From the repository root, with CMake, Ninja, Python 3 and Android NDK r28 available:

```sh
runner=flavors/haipro/liveos/inference
"$runner/build.sh" android
"$runner/build.sh" fast
"$runner/build.sh" host
python3 -B "$runner/test-inference.py" out/dev2/inference/host/liveos-infer /path/to/model.gguf
```

Set `ANDROID_NDK` to override the NDK path. The default is NDK 28.0.13004108 under `ANDROID_HOME`. Each build writes `out/dev2/inference/<target>/liveos-infer`, `BUILD.txt`, two license files and `SHA256SUMS`. The Android target uses the standard arm64-v8a instruction set and a minimum API of 28. The optional fast target requires ARMv8.2-A with dot product and FP16 arithmetic. It checks `asimddp`, `fphp` and `asimdhp` and returns `UNSUPPORTED_CPU` if any is missing. Select the portable binary for other hardware. When packaging the worker include both MIT notices and verify the specific binary hash independently. Model licenses and provenance must be checked separately.

## Process contract

```sh
liveos-infer -m /absolute/path/to/model.gguf --ctx-size 8192 --threads 4 --jsonl
```

One UTF-8 JSON object per line, one response per request. There is no startup message on success. For example, a caller targeting a model with ChatML special tokens can submit this self-contained request.

```json
{"prompt":"<|im_start|>user\nOutput a digit.<|im_end|>\n<|im_start|>assistant\n","grammar":"root ::= [0-9]","max_tokens":8,"temperature":0,"stop":["\n"],"reset":true}
```

- `prompt` is required. Pass the complete prompt on each request, including the model's special tokens. The tokenizer recognizes special tokens in the text. The caller must handle any untrusted delimiters before formatting.
- Optional `grammar` is a trusted [GBNF grammar](https://github.com/ggml-org/llama.cpp/blob/1579b02545274244eb159d204218d8dfab37baf0/grammars/README.md) of up to 64 KiB with the rule `root`. Use a bounded grammar supplied by the caller. Validate the actual response before executing any tool.
- `max_tokens` defaults to 512 and is capped by the remaining context. `temperature` defaults to 0 for greedy decoding. A positive value through 2 uses top-k 40 and top-p 0.95. `stop` accepts at most 16 nonempty strings up to 256 bytes each. Stops are excluded from the returned text even when split across tokens.
- KV reuse is limited to the longest exact common token prefix, leaving at least one input token for fresh logits. `reset:true` clears the cache before the request. A failed request clears it too. Always close the process when an ownership boundary changes.
- Success has `ok:true`, `text`, `finish_reason` (`eog`, `stop` or `length`), `prompt_tokens`, `cached_tokens`, `completion_tokens`, `prefill_ms`, `decode_ms` and `elapsed_ms`. Timing excludes initial model loading and pipe I/O. The completion count excludes EOG but includes tokens consumed for explicit stop strings. Length-limited text may be incomplete. Never treat it as a complete command without checking.
- A request is limited to 1 MiB. Errors have `ok:false` and a fixed `error` code. `INVALID_REQUEST`, `INVALID_ARGUMENT`, `EMPTY_PROMPT`, `INPUT_TOO_LARGE`, `INVALID_GRAMMAR`, `INVALID_STOP` and `CONTEXT_LIMIT` require fixing the input. On process failure, model-load failure or timeout, discard the incomplete response and any KV reuse. Never replay an already issued side effect automatically.
- Without `--jsonl`, stdin through EOF is a single raw prompt. Stdout carries only the generated text on success. Optional `--grammar-file`, `--stop`, `--temp` and `--n-predict` set defaults. The bound worker is not a sandbox. Do not expose raw process parameters to model output.

The local protocol exercise verifies text generation and cache behavior only. A full phone test must still prove that a real user request reaches this worker through the production turn path and that the Agent validates what actually changed.
