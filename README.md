# PixelSentinel

A two-part TSCM (Technical Surveillance Counter‑Measures) change‑detection
toolset — a phone client that captures Before/After photographs in the
field, and a paired desktop server that ingests phone evidence and
maintains a persistent case‑based library on a larger screen.

## Repository layout

```
.
├── app/        Android phone client (Kotlin, AndroidX, CameraX, Room).
│               Captures or imports Before/After pairs, runs change
│               detection locally, persists scans to history, and exports
│               saved scans as PixelSentinel Evidence Packs (zip).
│               Also reads bead tamper seals (see docs/seal-mode.md).
│
└── desktop/    Go (Gin) backend + React/TypeScript frontend served as a
                single self-contained binary at http://localhost:7421.
                Maintains a multi-case evidence library on disk and accepts
                Evidence Pack imports from the phone over LAN.
```

## Building

### Phone (`app/`)
Needs the Android SDK and a JDK (17 or newer) to launch Gradle; Gradle
fetches the JDK 21 its daemon is pinned to if you don't have one.
```sh
./gradlew assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

Tests run on the JVM, no device needed:
```sh
./gradlew testDebugUnitTest
```
They cover seal mode end to end on rendered photos, and start the real
activity under Robolectric to walk every screen.

### Desktop (`desktop/`)
Go 1.25+ and Bun required. The Go binary embeds `frontend/dist`, so the
frontend has to be built first.
```sh
cd desktop
cd frontend && bun install && bun run build && cd ..
go build -o pixelsentinel .
./pixelsentinel
```
The server prints the data directory and a generated **pairing token** on
startup — phones must present this token in the
`X-PixelSentinel-Token` header to import scans. The token is stored at
`<data>/config.json` so it persists across restarts.

Useful flags (each also has an environment variable):

```
--addr :7421            listen address          PIXELSENTINEL_ADDR
--data ~/.pixelsentinel data directory          PIXELSENTINEL_DATA
                        (default $XDG_DATA_HOME/pixelsentinel, else ~/.pixelsentinel)
```

Checks, from `desktop/`:

```sh
go vet ./... && go test ./...
cd frontend && bun run typecheck
```

For UI work, `bun run dev` in `desktop/frontend` serves the UI with hot
reload on port 3000 and proxies `/api` to a `pixelsentinel` running on
`localhost:7421` (override with `PIXELSENTINEL_BACKEND`).

### Who can talk to the server

The server listens on every interface by default so phones on the LAN can
reach it. Every route except `GET /api/v1/info` is gated:

- **The UI on the same machine needs no token.** That means a connection
  from loopback, addressed to `localhost` / `127.0.0.1` / `[::1]`, and not
  sent on behalf of some other website. Open the UI as
  `http://localhost:7421` — reaching it by the machine's LAN IP or hostname
  counts as remote, even from the machine itself.
- **Everything else needs the pairing token** (`X-PixelSentinel-Token`, or
  `Authorization: Bearer`). That includes phones, other computers, and a
  reverse proxy running on the same machine.

Traffic is plain HTTP, so the token and the evidence are readable to
anyone who can sniff the network between phone and desktop. Keep it to a
network you trust, or put TLS in front of it. To keep the server off the
network entirely, run it with `--addr 127.0.0.1:7421`.

### Desktop, native window (`desktop/native/`)
A thin OS-WebView wrapper that opens PixelSentinel in a real native
window instead of a browser tab. Uses the headless `pixelsentinel`
binary as a subprocess, so it inherits everything — same library, same
API, same UI. Build deps differ per OS (CGO + WebKit2GTK / WebView2 /
WKWebView). See [`desktop/native/README.md`](desktop/native/README.md)
for the per-platform recipe.

## Phone → desktop: Evidence Packs

The phone exports any saved scan as an **Evidence Pack v1** — a single zip
containing:

```
manifest.json    metadata + analysis params + alignment points,
                 plus SHA-256 digests of the images and an ECDSA P-256
                 signature from the phone's Android Keystore key
before.jpg
after.jpg
result.png       optional, only when the scan has been analysed
```

On import the desktop checks the digests and signature and records the
verdict on the scan. Unsigned packs and packs from unknown keys still
import — the UI flags them instead — and each scan is hash-chained to the
previous one in its case so later tampering with stored files shows up in
the case's ledger.

You can ship the pack to the desktop by any channel; the simplest is the
phone's share sheet. The desktop accepts it at:

```
POST /api/v1/import/pack
  Content-Type: application/zip   (or multipart/form-data with field "pack")
  X-PixelSentinel-Token: <pairing token>
  ?caseId=<existing case id>      (optional; auto-creates a case if absent)
```

### v1 API surface (cases / scans)

```
GET    /api/v1/info                                 — public, server identity
GET    /api/v1/cases                                 — list cases
POST   /api/v1/cases                                 — create case
GET    /api/v1/cases/:id                             — get case
DELETE /api/v1/cases/:id                             — delete case + scans
GET    /api/v1/cases/:id/scans                       — list scans in a case
GET    /api/v1/cases/:id/ledger                      — verify the case's hash chain
GET    /api/v1/cases/:id/scans/:sid                  — get scan metadata
PATCH  /api/v1/cases/:id/scans/:sid                  — edit label / target
GET    /api/v1/cases/:id/scans/:sid/files/:filename  — fetch an image
DELETE /api/v1/cases/:id/scans/:sid                  — delete scan
POST   /api/v1/import/pack                           — ingest Evidence Pack
GET    /api/v1/trust/fingerprints                    — list trusted phone keys
POST   /api/v1/trust/fingerprints                    — trust a key fingerprint
DELETE /api/v1/trust/fingerprints/:fingerprint       — stop trusting it
```

Access follows the rules under [Who can talk to the server](#who-can-talk-to-the-server).

The legacy single‑shot endpoints (`/api/upload/before`, `/api/analyze`,
`/api/warp`, etc.) are still served for the UI's Quick Analysis page, behind
the same gate — they will move into the case‑based API in a follow‑up.

## Tamper seals (phone)

The phone app's **Seals** tab reads a physical tamper seal: a window of loose
coloured beads, with a printed mark at each corner, that is photographed when
a case is closed and again on return. The app straightens both photos using
the marks, compares the bead pattern cell by cell and answers INTACT, LOOK
CLOSER or CHANGED. The reference is hashed and signed with the phone's
Keystore key and re-verified before every check.

[docs/seal-mode.md](docs/seal-mode.md) has the workflow, what a case needs to
provide (corner marks, beads, window), how the matching works and its limits.

## Roadmap

- Tune seal matching against photos of a real printed case; export seals to
  the desktop library.

- Auto‑alignment via ORB + RANSAC; manual point picking as fallback only.
- Move Quick Analysis off the legacy single‑shot endpoints.

## Attribution

The `desktop/` tree was forked from
[skinnyrad/TSCM-Change-Detection](https://github.com/skinnyrad/TSCM-Change-Detection)
(MIT, © 2024 Skinny R&D). The full upstream license is preserved in
`desktop/LICENSE`. The pure-Go imgproc core is unchanged from upstream;
everything else — module path, port, persistent library, /api/v1 surface,
Evidence Pack format, phone client — is original to PixelSentinel.

The `app/` tree is original Kotlin code that links the same change-detection
analysis core through the bundled `tscmlib.aar`.
