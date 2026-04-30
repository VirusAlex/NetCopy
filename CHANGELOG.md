# Changelog

All notable changes to NetCopy go here. Each release section follows
[Keep a Changelog](https://keepachangelog.com) and the project uses
[Semantic Versioning](https://semver.org/) — though `0.x` is treated as
pre-1.0, so any release in this line may break compatibility.

## [0.4.0] — 2026-04-30

First release-candidate-quality build for v1.0.0. Closes the audit findings
that blocked a confident production tag (security, license, no-delete invariant
enforcement). State-file format gains a `schemaVersion` field so future
breaking changes can be detected on read.

### Security

- **No-delete invariant is enforced again.** ArchUnit was silently a no-op on
  JDK 25 in v0.3.x (`Unsupported class file major version 69`); every
  production class was dropped at import time and the rules passed against an
  empty class set. Bumped to ArchUnit 1.4.0 + a sanity assert that fails the
  build if fewer than 50 production classes are imported.
- **Symlink-traversal hardening.** `FileChannel.open` now opens with
  `LinkOption.NOFOLLOW_LINKS` everywhere on the data plane, so an authenticated
  peer cannot register a manifest containing a symlink-traversed path and
  exfiltrate out-of-root content via `GET /api/blob` or the TCP
  `REQUEST` frame. `/api/manifest/register` additionally rejects entries
  whose on-disk type isn't a regular file.
- **Backend `acknowledgeOverwrite` enforcement.** The UI's "I understand this
  destroys files" checkbox is now also enforced server-side: a `POST
  /api/transfers` with `conflictPolicy=overwrite` that does not include
  `acknowledgeOverwrite: true` is rejected with `400`.
- **Token-in-URL scope reduced.** The `?token=...` fallback for the auth
  filter is now restricted to the WebSocket handshake (`/ws/*`); REST routes
  require the `X-NetCopy-Token` header. URLs like
  `GET /api/blob/...?token=...` no longer authenticate, so the token cannot
  leak into proxy / browser-history / access logs.
- **`/api/browse/stats` no longer follows symlinks.** The walk is now
  `NOFOLLOW_LINKS` with a `maxDepth` cap; previous behaviour could descend
  symlink farms / hit `FileSystemLoopException` and consume request threads.
- **PathResolver** rejects NUL bytes explicitly.
- **State files** (`<state-dir>/jobs/*.json`) are now created with `0600`
  permissions on POSIX filesystems instead of inheriting the default umask.

### Reliability / resource limits

- `ManifestRegistry` now actually starts its background TTL eviction task; in
  v0.3.x the cleanup method existed but was never called from `App.boot`,
  so manifests accumulated forever on long-running daemons. Also added a
  hard cap on entries.
- TCP server: added a HELLO read timeout, post-HELLO idle timeout, and a
  per-server connection cap. Slowloris-style hold-an-idle-socket attacks no
  longer pile up file descriptors.
- WebSocket: per-session subscription cap to bound memory growth.
- HTTP request bodies are now capped by Javalin's `maxRequestSize`.
- `RelayRoutes` reuses one `HttpClient` instead of allocating (and leaking
  selector threads) per request.

### Correctness / docs

- `FileFinalizer.FinalizeResult.hashHex` was labelled XXH3-128 in javadoc but
  has actually been SHA-256 since the streaming Xxh3 limitation was hit. The
  field is now `sha256Hex`; the wire-level per-chunk XXH3 verification is
  unchanged.
- README endpoint list, sidecar contents (now lists `chunks.hashes`),
  `tasks/contracts/data-formats.md` (lowercase enums, TCP proto v2,
  `DataEndV2` frame) updated to match the implementation.
- Drop "Debian" framing from `pom.xml` description (already done in README in
  v0.3.3).

### Build / packaging

- Project now ships with an `Apache-2.0` `LICENSE` file and a `NOTICE` listing
  bundled third-party licenses. Container image `org.opencontainers.image.licenses`
  label switched from `NOASSERTION` to `Apache-2.0`.
- `pom.xml` gained `<licenses>`, `<scm>`, `<url>`, `<developers>`,
  `<inceptionYear>`. Version is `0.4.0-SNAPSHOT` on `main`; the release
  workflow rewrites it to the tag value.
- Docker image is built multi-arch (`linux/amd64,linux/arm64`).
- Dockerfile: added `HEALTHCHECK` against `/api/health`; pinned base
  images to SHA-256 digests; `gosu` binary now verified against an
  upstream-published SHA-256.
- `:latest` tag is now only pushed for non-`0.x` versions, matching the
  README claim.
- CI gained a `concurrency` group so superseded PR pushes cancel the older
  run.
- Added `.dockerignore` so local `docker build` doesn't ship the entire
  worktree (target/, .git, .worktrees/, …).

### State / migration

- `JobState` and `SidecarMeta` records gained a `schemaVersion` field
  (currently `1`). Future breaking changes will bump this; readers reject
  unknown major versions.

## [0.3.3] — 2026-04-30

UX + Performance modal fix. See
https://github.com/VirusAlex/NetCopy/releases/tag/v0.3.3.

## [0.3.2] — 2026-04-30

Cross-panel match highlight (files). See release page.

## [0.3.1] — 2026-04-30

Selection stats, pre-flight free-space check, per-file progress bars,
batched bitmap fsync. See release page.

## [0.3.0] — 2026-04-30

TCP wire-protocol v2 (single-pass hash + stream on source). See release page.

## [0.2.x] — 2026-04-29

Initial Docker / multi-host work. See git history.
