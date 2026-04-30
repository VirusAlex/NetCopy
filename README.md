# NetCopy

Fast multi-stream file transfer between two trusted hosts in a LAN. Built for the
"copy a few hundred GB between my Debian box and your Debian box" case where
NFS is overkill, `scp` is single-stream, and `rsync` does not give you a
browsable UI or live progress.

NetCopy runs as a single self-contained JAR on each host. Both peers serve and
receive at the same time over an authenticated control plane (HTTP + WebSocket)
and a parallel data plane (HTTP/1.1 with `Range` requests, or a custom TCP
framing protocol). Transfers resume after kill/network drop via per-file
sidecar bitmaps and a JSON job store.

NetCopy is **not**:

- a sync tool — it never deletes anything on either side, by design and
  enforced by ArchUnit tests,
- a public-internet tool — it assumes a trusted LAN; the only auth is a shared
  bearer token,
- a backup tool — there is no scheduling, snapshotting, or retention.

## Quick start

You have two equivalent ways to run NetCopy on each Debian host: a Docker
container (recommended — no JDK install) or a plain JAR.

### Docker (no JDK required)

```bash
mkdir -p ~/.netcopy/state
docker run -d --name netcopy \
    --user "$(id -u):$(id -g)" \
    -p 7777:7777 -p 7778:7778 \
    -v /srv/share:/share:ro \
    -v /srv/incoming:/incoming \
    -v ~/.netcopy/state:/var/lib/netcopy \
    ghcr.io/virusalex/netcopy:latest
docker logs netcopy | head            # grab the auto-generated token
```

The image always serves the host paths mounted at `/share` (read-only,
exposed to the peer) and `/incoming` (the destination for incoming files).
`/var/lib/netcopy` holds resume state — **use a bind-mount** to a host
directory you own, NOT a Docker named volume. Docker creates named-volume
mount points as root, which blocks unprivileged container users (which is
what `--user "$(id -u):$(id -g)"` makes you) from writing into them. A
bind-mount to `~/.netcopy/state` (created by you) keeps ownership sane.

To pin a specific version, use `ghcr.io/virusalex/netcopy:0.2.4` (or
`:main` for the rolling pre-release built from the latest `main` commit).

#### File ownership: run as the host user

The image's `Dockerfile` sets `USER 10001:10001` (a service-account uid
that doesn't exist on most hosts). Without `--user`, every file NetCopy
writes to `/incoming` will be owned by uid `10001`, and you'll need
`sudo` to read or move them as your real user. **Always pass
`--user "$(id -u):$(id -g)"`** so the container runs as you and the
created files are owned by you.

If you've already run NetCopy without `--user` and have files (in
`/incoming`) owned by `10001`:

```bash
sudo chown -R "$(id -u):$(id -g)" /srv/incoming
```

Then re-run with `--user` and you're back to normal Unix permissions.

If you'd been using a Docker **named volume** for state (`-v
netcopy-state:/var/lib/netcopy` from older docs), `docker volume rm` it
and switch to a host bind-mount as shown above — chown'ing the named
volume's contents won't help because the parent mountpoint stays
root-owned by Docker, so a freshly-volumed run still can't write into
it. Migrating in-flight transfers across that switch is not currently
supported; cancel them in the UI before swapping the mount.

Alternative: if you really want files to belong to a different non-root
user (e.g. a dedicated `media` account), pass that uid/gid instead —
e.g. `--user 1500:1500`. The container only needs read access to
`/share` and read+write to `/incoming` and `/var/lib/netcopy`.

### Plain JAR (needs JDK 25)

```bash
sudo apt-get install -y openjdk-25-jre-headless
# put netcopy.jar somewhere convenient
mkdir -p ~/netcopy && cp /path/to/netcopy.jar ~/netcopy/
```

Start the daemon on `deb1`:

```bash
java -jar ~/netcopy/netcopy.jar \
    --bind 0.0.0.0 --port 7777 --tcp-port 7778 \
    --shared-root /srv/share \
    --receive-root /srv/incoming
```

The first line printed on stdout is the auth token, e.g.

```
=== NetCopy auth token (use this on the peer to connect) ===
8oFqA7n2_kZLpW6cV8kx-mVxYkpJ4u2QH6n0uZ4u2dE
===========================================================
```

Start the daemon on `deb2` with the **same** token (or a different one — both
hosts only need to know the other's token, not their own):

```bash
java -jar ~/netcopy/netcopy.jar \
    --bind 0.0.0.0 --port 7777 --tcp-port 7778 \
    --shared-root /home/me/Videos \
    --receive-root /home/me/Downloads \
    --token 8oFqA7n2_kZLpW6cV8kx-mVxYkpJ4u2QH6n0uZ4u2dE
```

Open the UI from a browser on either host:

```
http://deb1:7777/
http://deb2:7777/
```

In the UI, paste the peer's URL (`http://deb2:7777`) and the peer's token,
browse the peer's `--shared-root`, select files or folders, pick a
`--receive-root` on the local side, and start the transfer. Progress is live
over WebSocket; killing the process and restarting with the same `--state-dir`
resumes from the last verified chunk.

## CLI flags

All flags are optional except that you almost certainly want at least one
`--shared-root` (so the peer can pull from you) and at least one
`--receive-root` (so you have somewhere to write).

| Flag | Default | Description |
|---|---|---|
| `--bind` | `0.0.0.0` | HTTP/WS bind address. |
| `--port` | `7777` | HTTP port. Serves UI, REST, and WebSocket on this port. |
| `--tcp-port` | `7778` | Custom TCP blob server port. Set to `0` to disable and use HTTP-only data plane. |
| `--shared-root` | (none) | Directory exposed to the peer as a read-only outbound source. Repeatable. |
| `--receive-root` | (none) | Directory the peer is allowed to write into. Repeatable. |
| `--state-dir` | `$XDG_STATE_HOME/netcopy` | Where `jobs/<id>.json` resume files are stored. |
| `--token` | random | Shared bearer token. If absent, a 256-bit URL-safe random token is generated and printed to stdout on startup. |
| `--file-parallelism` | `4` | Maximum number of files transferred in parallel within one job. |
| `--chunks-per-file` | `8` | Maximum number of chunks transferred in parallel per file. |
| `--chunk-size` | `8MB` | Chunk size for files below `--large-threshold`. Accepts `KB`/`MB`/`GB` suffixes. |
| `--chunk-size-large` | `32MB` | Chunk size for files above `--large-threshold`. |
| `--large-threshold` | `1GB` | Files larger than this use `--chunk-size-large`; smaller files use `--chunk-size`. |
| `--follow-symlinks` | `false` | If `true`, symlinks under `--shared-root` are dereferenced; otherwise they are transferred as symlinks. |
| `--help`, `-h` | | Show help. |
| `--version`, `-V` | | Print version. |

Example for a fat 10 GbE link between two well-tuned hosts:

```bash
java -jar netcopy.jar \
    --shared-root /tank/media --receive-root /tank/incoming \
    --file-parallelism 8 --chunks-per-file 16 \
    --chunk-size-large 64MB --large-threshold 256MB
```

## Architecture

NetCopy splits cleanly into a **control plane** and a **data plane**.

```
+------------------ host A ------------------+         +------------------ host B ------------------+
|  Browser UI  (Alpine.js + WebSocket)       |         |  Browser UI                                |
|        |                                    |        |        |                                    |
|  Javalin: REST + /ws/progress  (port 7777)  |<------>|  Javalin: REST + /ws/progress  (port 7777)  |
|        |                                    |  ctrl  |        |                                    |
|  ManifestPlanner / ManifestRegistry         |        |  ManifestPlanner / ManifestRegistry         |
|        |                                    |        |        |                                    |
|  TransferEngine + ChunkWorker pool          |        |  TransferEngine + ChunkWorker pool          |
|     |          |                            |  data  |     |          |                            |
|  HttpPuller  TcpPuller  (port 7778 server)  |<------>|  HttpPuller  TcpPuller  (port 7778 server)  |
|     |          |                            |        |     |          |                            |
|  SidecarStore (data.partial + chunks.bitmap + meta.json)                                            |
|  JsonJobStore (<state-dir>/jobs/<id>.json)                                                          |
+---------------------------------------------+         +---------------------------------------------+
```

**Control plane (HTTP + WebSocket via Javalin, port 7777):**

- `GET /api/health` — liveness probe (no auth).
- `GET /api/browse` — list a directory under one of the peer's `--shared-root`s.
- `POST /api/manifest` — ask the peer to plan a transfer; returns a
  `manifestId` plus a flat list of files, sizes, mtimes, and chunk plans.
- `POST /api/transfers` — start a job locally that will pull a manifest from
  a remote peer. Persists a `JobState` in `<state-dir>/jobs/<id>.json`.
- `GET /api/transfers/{id}` — poll job state.
- `WS /ws/progress` — live `ProgressEvent`s (subscribed per `transferId`).

**Data plane (two interchangeable protocols):**

- `GET /api/blob/{manifestId}/{fileId}` with HTTP `Range` headers, served by
  Javalin via `FileChannel.transferTo`.
- A custom binary TCP protocol on port 7778: framed `[len:u32][type:u8][payload]`
  with `HELLO`/`REQUEST`/`DATA_HEAD`/`DATA`/`DATA_END`/`ERR`/`BYE`. Designed to
  reuse one connection across many `pullChunk` calls and avoid HTTP parsing
  overhead at the price of a more interesting wire format.

The protocol is selected per job at start time. See
[docs/protocol-comparison.md](docs/protocol-comparison.md) for benchmarks.

**State and resume:**

- Each in-progress target file owns a sidecar directory `<file>.netcopy/`
  containing `data.partial` (sparse, written at offsets), `meta.json`
  (size, mtime, chunk plan), and `chunks.bitmap` (1 bit per chunk, set after
  the chunk is downloaded **and** its xxh3-128 hash verified).
- After all chunks are verified, `FileFinalizer` rehashes the whole file and
  atomic-renames `data.partial` to the final target path.
- A job's overall state lives in `<state-dir>/jobs/<id>.json` (one JSON per
  job). On startup, `ResumeManager` loads any `RUNNING`/`PAUSED` jobs and
  reattaches to their sidecars; chunks already marked done in the bitmap are
  skipped.
- The peer's manifest is captured in the job at planning time, so a transfer
  is reproducible even if the peer reboots between runs. If the source file's
  size or mtime changed since planning, the job fails with `source_changed`
  rather than silently writing garbage.

## Security

NetCopy is a "trusted LAN, two friendly admins" tool. Its security model is
small and explicit.

- **Shared bearer token.** Every `/api/*` call (except `GET /api/health`) and
  every WebSocket connection must present the token in `X-NetCopy-Token`
  (or `?token=...` for browsers that cannot set custom headers on WS). On the
  TCP data plane, the very first frame must be a valid `HELLO` carrying the
  token; otherwise the connection is closed with `ERR_UNAUTHORIZED`.
  Enforcement lives in a single `TokenGate` class.
- **Sandboxed roots.** The peer can only read paths under one of your
  `--shared-root`s and can only write under one of your `--receive-root`s.
  All path resolution goes through `PathResolver`, which canonicalises the
  user-supplied path, joins it with the root, and re-checks containment;
  any escape attempt (`../`, absolute paths, symlink traversal when symlinks
  are off) raises `SecurityException` and aborts the request.
- **No-delete invariant.** NetCopy is forbidden, statically, from deleting or
  overwriting user data outside of one whitelisted code path
  (`SafeFileOps.atomicRename` with `ConflictPolicy.OVERWRITE`, which itself
  only triggers from an explicit UI action). An ArchUnit test in
  `src/test/java` rejects any production code that calls `Files.delete*`,
  `File.delete`, or `Files.move(... REPLACE_EXISTING)` outside that one
  method. Sidecar directories under `<file>.netcopy/` are also never deleted
  by NetCopy itself; they are left for the user or the next run to clean up.
- **No TLS.** The token travels in cleartext. NetCopy assumes the LAN is
  trusted. If you need to cross an untrusted network, tunnel it (WireGuard,
  SSH port-forward, stunnel) — do not expose port 7777 or 7778 to the
  internet.

## HTTP vs TCP protocols

Both protocols carry exactly the same bytes (file contents, in chunks, with
xxh3-128 verification). They differ in how they framed and multiplexed:

- **HTTP**: one `GET /api/blob/{manifestId}/{fileId}` per chunk, with a
  `Range: bytes=offset-end` header. Connection reuse via keep-alive. Server
  uses `FileChannel.transferTo` to splice file pages straight to the socket.
  Pro: trivial to debug with `curl`, plays nice with proxies. Con: HTTP
  parsing overhead on every chunk; one TCP connection per concurrent chunk.
- **TCP**: one long-lived connection per peer, multiplexed by `reqId`. Custom
  framing (see `tasks/contracts/data-formats.md` for the wire layout). Pro:
  fewer round-trips, less parsing, payload hash sent inline in `DATA_HEAD`.
  Con: needs its own port (`--tcp-port`); not curl-debuggable.

Quantitative comparison (throughput, CPU%, latency to first byte, behaviour
under packet loss) is produced by the V5 verification pass — see
[docs/protocol-comparison.md](docs/protocol-comparison.md).

## Building from source

Requires JDK 25 and Maven (the wrapper `mvnw` is committed).

```bash
./mvnw -B verify
```

This runs unit tests and ArchUnit rules, then produces a shaded
self-contained JAR at `target/netcopy.jar`. Integration tests (two-node
in-JVM scenarios) live behind the `integration` profile:

```bash
./mvnw -B -Pintegration verify
```

## Downloads

Two distribution channels, both populated by the same release workflow:

**Container images** on
[ghcr.io/virusalex/netcopy](https://github.com/VirusAlex/NetCopy/pkgs/container/netcopy):

| Tag | When updated |
|---|---|
| `latest` | Highest tagged stable release (`vX.Y.Z`), once 1.x ships. |
| `<version>` (e.g. `0.1.0`) | Pinned to that tag, never overwritten. |
| `main` | Rolling — overwritten by every push to `main`. Pre-release. |

**Plain jars** on
[GitHub Releases](https://github.com/VirusAlex/NetCopy/releases):

- Stable tag releases attach `netcopy-<version>.jar`.
- The rolling `Main snapshot` release attaches the latest `main` build's jar
  (also overwritten on every push). Useful if you want a JAR but don't want
  to wait for a tag.

There are no Maven Central artifacts; NetCopy is a daemon, not a library.

## Releasing

Cutting a release is a one-step process driven by a git tag.

```bash
# 1. Bump CHANGELOG / docs as needed, commit on main.
# 2. Tag the commit. The tag name drives both the GitHub Release version
#    AND the docker image version.
git tag v0.1.0
git push origin v0.1.0
```

GitHub Actions then runs `.github/workflows/release.yml`:

1. Sets the pom version to the tag (`v0.1.0` → `0.1.0`).
2. Runs `./mvnw -B verify` (full test suite + shaded jar).
3. Renames `target/netcopy.jar` → `release/netcopy-0.1.0.jar`.
4. Builds and pushes a Docker image to GHCR:
   `ghcr.io/virusalex/netcopy:0.1.0` and `:latest` (latest only when the
   version is not 0.x).
5. Creates a GitHub Release titled "NetCopy 0.1.0" with auto-generated
   notes (commits since the previous tag) and the jar attached. `0.x`
   releases are flagged as pre-release by default.

The same workflow also fires on every push to `main`, but as a *snapshot*
build: it pushes `ghcr.io/virusalex/netcopy:main` and rewrites the rolling
`Main snapshot` Release on GitHub. No tag bump needed; the previous
snapshot's tag is deleted and recreated each time.

Tags must be `v<semver>`; anything else only triggers the snapshot path.
To delete a botched stable release, remove the tag
(`git push --delete origin v0.1.0`) **and** delete the Release in the
GitHub UI before re-tagging.

## Project layout

```
src/main/java/dev/netcopy/
├── App.java                 — picocli entry point, Javalin wiring
├── config/                  — RuntimeConfig, PathResolver, TokenGate
├── server/                  — REST routes (Browse, Manifest, Hash, Blob), WebSocket
│   └── tcp/                 — BlobTcpServer + Frame + FrameCodec
├── transfer/                — ManifestPlanner, ChunkPlanner, ChunkWorker,
│                              BlobPuller (Http/Tcp impls), FileFinalizer,
│                              ThroughputMeter, TcpConnectionPool
├── state/                   — SidecarStore, ChunkBitmap, JsonJobStore, JobState
├── hash/                    — Xxh3Hasher, ChunkVerifier, HashCache
├── fs/                      — SafeFileOps, ConflictResolver (the only writers)
├── progress/                — ProgressBus + sealed ProgressEvent hierarchy
└── util/                    — ByteUnits and friends
```

UI assets are bundled under `src/main/resources/web/` and served as static
files by Javalin at `/`.

The `tasks/` directory holds the wave-based development plan; the
`tasks/contracts/` subdirectory contains frozen API definitions
(REST schemas, sealed-interface signatures, TCP wire format). These are
authoritative — implementations match them, not the other way round.

## Known issues

- **Windows + Java NIO `Selector` loopback.** On some Windows hosts (notably
  with certain antivirus suites or VPN clients running in user mode), Java's
  NIO `Selector` self-pipe wakeup over loopback can hang or be silently
  dropped, which manifests as the TCP blob server failing to accept
  connections from `127.0.0.1`. NetCopy's primary supported platform is
  Linux; on Windows, run on a real LAN address rather than `127.0.0.1`,
  temporarily disable the AV/VPN, or set `--tcp-port 0` to fall back to the
  HTTP data plane.
- **`source_changed` after long pauses.** A transfer that is paused for hours
  while the source file is actively being edited will fail-safe rather than
  produce a corrupted target. Re-plan the manifest from the UI to pick up the
  new content.
- **Sidecar leftovers.** A cancelled transfer leaves `<file>.netcopy/`
  directories under the receive root. By the no-delete invariant, NetCopy
  will not clean them up automatically. They are safe to delete manually.

More: see [docs/troubleshooting.md](docs/troubleshooting.md).

## Contributing

Development is organised in **waves** under `tasks/`:

- `tasks/wave0/` — skeleton & CI
- `tasks/wave1/` — leaf libraries (paths, hashing, framing, sidecar, jobs)
- `tasks/wave2/` — server-side routes and TCP server
- `tasks/wave3/` — client-side pullers and finalizer
- `tasks/wave4/` — engine, UI, docs
- `tasks/verify/` — ArchUnit, contract tests, resume scenarios, two-node
  integration, protocol benchmarks

Each task is a single Markdown file describing scope, dependencies, files
to create, and acceptance criteria. The frozen API surface between waves
lives in `tasks/contracts/` (`interfaces.md` for Java signatures,
`data-formats.md` for JSON schemas and the TCP wire format). Changes to
those contracts require coordination because parallel tasks depend on them.

Workflow:

1. One task per branch: `task/T<id>-<slug>`, typically in a git worktree
   under `.worktrees/`.
2. Each task only writes files listed in its own `Создаваемые файлы`
   section. Shared files (`pom.xml`, `App.java`, `ArchitectureTest.java`)
   are owned by exactly one task at a time.
3. Agents commit locally; the human team lead opens the PR, reviews CI,
   and squash-merges.
4. Forbidden in production code, forever: `Files.delete*`, `File.delete`,
   and `Files.move(..., REPLACE_EXISTING)` outside the whitelisted path in
   `SafeFileOps`. ArchUnit will reject the build.
