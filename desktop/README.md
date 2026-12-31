# PixelSentinel desktop server

Single self-contained Go binary that serves the PixelSentinel evidence
library at `http://localhost:7421`. Forked from
[skinnyrad/TSCM-Change-Detection](https://github.com/skinnyrad/TSCM-Change-Detection)
(MIT, © 2024 Skinny R&D); the upstream's pure-Go image-processing core
is preserved unchanged under `internal/imgproc/`.

For build instructions, the API surface, the Evidence Pack format and the
overall project layout, see the [top-level README](../README.md).

## Quick run

```sh
cd frontend && bun install && bun run build && cd ..
go build -o pixelsentinel .
./pixelsentinel
```

The server prints its data directory and pairing token on startup. Phones
must present the token in the `X-PixelSentinel-Token` header to import
Evidence Packs.

## Layout

```
main.go                          CLI entry point (flags, embedded frontend)
internal/server/                 route wiring, listener, shutdown
internal/api/                    legacy /api/* handlers (Quick Analysis)
internal/api/v1/                 /api/v1/* handlers (cases, scans, import, trust) + auth
internal/library/                on-disk case + scan store, hash chain, trusted signers
internal/evidencepack/           Evidence Pack v1 reader + signature verification
internal/imgproc/                pure-Go change detection (from upstream, unchanged)
internal/state/                  in-memory single-shot state (Quick Analysis)
frontend/                        React 19 + TS frontend (built with Bun)
native/                          optional native-window shell (build tag `native`)
```
