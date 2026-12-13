# Local TypeScript diagnostic filter

This helper checks one proposed TypeScript or TSX file against its previous contents. It detects newly introduced TS2304 (unresolved name), TS2339 and TS2551 (missing property) diagnostics. It does not compile the project, emit JavaScript or evaluate user code. A clean result alone cannot establish correctness or authorize activation.

## Build and test

The build verifies the source archive for [microsoft/typescript-go at 89d5d5b](https://github.com/microsoft/typescript-go/tree/89d5d5b2849a0db0957065889ca58536fa6d2e4a) and uses Go 1.27.0. The compiler identifies itself as `7.1.0-dev`. Its internal API and generated library declarations are pinned to this revision. This archive contains 108 standard library declaration files with default Go embedding enabled. There is no npm build or TypeScript submodule checkout. The helper is an additional command compiled inside the upstream Go module. Its source does not modify the upstream packages.

From the repository root, choose new output directories.

```sh
tool=flavors/haipro/liveos/typecheck
python3 "$tool/build.py" --host --out out/typecheck/host
python3 -B "$tool/test_typecheck.py" out/typecheck/host/liveos-check
python3 "$tool/build.py" --out out/typecheck/arm64
(cd out/typecheck/arm64 && shasum -a 256 -c SHA256SUMS)
```

With a populated Go module cache, add `--archive /path/to/typescript-go.tar.gz --offline` to build without downloading anything. The archived source SHA-256 is `580bcd627ab04188180fc732d336c9d8c839b3607a54d9c55cb856cd3fae0098`. Both targets use `-mod=readonly` with the upstream `go.sum`, `-trimpath`, `-buildvcs=false` and `CGO_ENABLED=0`. For the Android target, `GOOS=android GOARCH=arm64 GOARM64=v8.0` produces a PIE with interpreter `/system/bin/linker64`. The pinned Android SHA-256 is `5f47a6d7ae2e69582df504f78156c56395421cada38b737a7ba2112008d1284e`. Keep the entire output directory together when distributing, including the upstream Apache-2.0 license, NOTICE, Go and module notices, build manifest and checksums. The generic `tsgo` CLI is not required.

## One request per process

Write one UTF-8 JSON object to stdin, close stdin, read one JSON result, and wait for a successful exit. No user text belongs in process arguments. The following host test uses illustrative in-memory source.

```sh
printf '%s' '{"path":"src/example.ts","before":"const p = {x: 1}","after":"const p = {x: 1}\np.unknown"}' | out/typecheck/host/liveos-check
```

```json
{"ok":true,"errors":[{"code":2339,"line":2,"column":3,"member":"unknown"}]}
```

- The only keys are `path`, `before` and `after`. Each must occur once and hold a string. The path is a relative name of at most 512 bytes. Only its `.ts` or `.tsx` extension selects the virtual filename. Each source is limited to 512 KiB and the serialized request to 7 MiB.
- Each version gets a fresh in-memory filesystem containing a fixed configuration and one source file, with embedded standard declarations. The compiler uses `noResolve`, `types: []`, `jsx: preserve` and `noEmit`. External packages, project declarations and other source files are unavailable. Unresolved imports can mask invalid properties through `any`. TypeScript diagnostic suppression directives also affect results.
- Diagnostic identity uses code, offending source span text and compiler message arguments. The baseline cancels at most one matching occurrence per finding, independently of line shifts. An identical error moved to a new location can disappear from the difference. If duplicate errors exist, the reported occurrence need not be the occurrence a human would identify as new.
- Coordinates refer to the candidate and use one-based lines and UTF-16 columns. Only a short ASCII identifier may appear as `member`. The worker never includes diagnostic prose, source excerpts or type arguments in its result. A member can still be sensitive. Keep it in the current private turn.
- `ok:false` means unavailable, including invalid input, syntax errors or more than 64 new findings. Treat timeout, nonzero exit, missing output and malformed output the same way. Do not infer success from an empty array in those cases.

This is an in-memory compiler boundary, not an OS sandbox. The worker exposes no host filesystem, process launch, plugin or network operation to the input. The caller still needs a low-privilege process, no credentials, cleared environment, a bounded output reader, a hard timeout and cancellation that reaps the process. Discard stderr. Go's 192 MiB memory target is a soft limit. Host tests exercise diagnostic behavior only and provide no evidence of device performance.

If the first newly detected error is a member access, the optional `available` list
contains up to 12 identifiers declared in the same file. The checker verifies accessibility,
handles optional access, and alternates between three sources of suggestions. It prioritizes
members referenced near the failing use on the same binding, callable members, and other
visible fields. A shadowing local with the same spelling is a different binding. Nearby
references are hints, not a guarantee of intent.

Only complete validated names that fit the repair message are passed to the model.
Member hints are private to the current turn. They do not establish that a proposed edit
behaves correctly, and do not grant new edit permissions.
