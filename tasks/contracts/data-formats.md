# Data formats — JSON schemas

All REST payloads and persisted JSON files use these shapes. Changes require maintainer review.

> **Note for v0.4.0+:** persisted state files (`<state-dir>/jobs/*.json` and
> `<file>.netcopy/meta.json`) carry a `schemaVersion` field. Readers MUST refuse
> any file with `schemaVersion > CURRENT_SCHEMA_VERSION` to avoid
> mis-interpreting a future format. Pre-v0.4.0 files have no field — Jackson
> defaults to 0, treated as `1` on read. Bumping the constant signals an
> intentional break.

---

## REST — `POST /api/manifest`

Request:
```json
{
  "rootIdx": 0,
  "baseSubdir": "Media",
  "paths": ["movies/big.mkv", "docs/"]
}
```

`baseSubdir` (optional, since v0.2.5) is the user's source-side breadcrumb. Entry
`relPath` values become relative to it, so the receiver lays out
`movies/big.mkv` under its target root **without** the `Media/` prefix that the
user navigated through.

Response (`Manifest`):
```json
{
  "manifestId": "9f6a2c8e-...",
  "rootIdx": 0,
  "baseSubdir": "Media",
  "totalBytes": 5500000000,
  "totalFiles": 3,
  "entries": [
    {
      "id": "f1",
      "type": "file",
      "relPath": "movies/big.mkv",
      "size": 5368709120,
      "mtime": 1714000000,
      "chunks": [
        { "idx": 0, "offset": 0, "len": 33554432 },
        { "idx": 1, "offset": 33554432, "len": 33554432 }
      ]
    },
    { "id": "d1", "type": "dir", "relPath": "movies/" },
    { "id": "s1", "type": "symlink", "relPath": "link", "target": "movies/big.mkv" }
  ]
}
```

`type ∈ {"file", "dir", "symlink"}`. Only `file` carries `size` / `mtime` / `chunks`. Only `symlink` carries `target`.

---

## REST — `POST /api/manifest/register`

Body: a complete `Manifest` (the JSON the source returned from `POST /api/manifest`).
Response: `204 No Content`.

Used when the puller resumes a transfer whose source restarted — the in-memory
registry on the source is gone and would otherwise reject every blob request as
"manifest not found". Re-registration is gated server-side: every FILE entry
must, with `NOFOLLOW_LINKS`, resolve to a regular file whose real path is still
inside the shared root. Symlink-traversed entries are rejected with `400`.

---

## REST — `GET /api/browse?root=<idx>&path=<rel>`

Response:
```json
{
  "root": "/home/user/share",
  "rootIdx": 0,
  "path": "movies",
  "entries": [
    { "name": "big.mkv", "type": "file", "size": 5368709120, "mtime": 1714000000 },
    { "name": "subs", "type": "dir" }
  ],
  "rootFree": { "usable": 723000000000, "total": 1000000000000 }
}
```

`rootFree` (v0.3.1+) reflects `Files.getFileStore(root)`. May be absent on
filesystems where the JVM cannot answer.

`GET /api/browse-local` has the same shape but takes a `--receive-root` index.

---

## REST — `POST /api/browse/stats`

Request:
```json
{ "rootIdx": 0, "kind": "shared", "baseSubdir": "Media", "paths": ["movies/", "docs/"] }
```

Response:
```json
{
  "totalFiles": 1234,
  "totalBytes": 56789012345,
  "perPath": [
    { "path": "movies/", "files": 1200, "bytes": 56000000000 },
    { "path": "docs/",   "files": 34,   "bytes": 789012345 }
  ]
}
```

Walks each path with `NOFOLLOW_LINKS` and a depth cap (`maxDepth=32`, v0.4.0+).

---

## REST — `POST /api/transfers`

Request:
```json
{
  "sourcePeerUrl": "http://192.168.1.10:7777",
  "sourcePeerToken": "...",
  "sourcePeerTcpPort": 7778,
  "manifest": { "manifestId": "9f6a2c8e-...", "...": "as returned by POST /api/manifest" },
  "protocol": "tcp",
  "targetRootIdx": 0,
  "targetSubdir": "from-host-a/2026-04-29",
  "conflictPolicy": "skip",
  "acknowledgeOverwrite": false,
  "parallelism": { "files": 4, "chunksPerFile": 8 }
}
```

- `manifest` MUST be the full manifest object (the puller has no copy locally;
  passing only `manifestId` is rejected with `400`).
- `conflictPolicy ∈ {"skip", "rename", "overwrite"}`.
- `acknowledgeOverwrite` (v0.4.0+) MUST be `true` when `conflictPolicy = "overwrite"`,
  otherwise the request is rejected with `400`. The UI sends what its checkbox
  state is; a scripted client must echo the same explicit acknowledgement.

Response:
```json
{ "transferId": "uuid", "state": "running" }
```

---

## REST — `GET /api/transfers/{id}`

Response:
```json
{
  "id": "uuid",
  "state": "running",
  "protocol": "tcp",
  "peerUrl": "http://192.168.1.10:7777",
  "totalBytes": 5500000000,
  "bytesDone": 1234567,
  "totalFiles": 3,
  "filesDone": 1,
  "currentThroughputBps": 102400000,
  "avgThroughputBps": 95000000,
  "createdAt": 1714000000000,
  "totalDurationMs": null,
  "files": [
    { "id": "f1", "relPath": "movies/big.mkv", "size": 5368709120,
      "bytesDone": 1234567, "state": "downloading", "hashHex": null }
  ],
  "metrics": {
    "sourceLatency": { "p50Ms": 1.4, "p95Ms": 5.2, "maxMs": 18.0 },
    "wireTime":      { "p50Ms": 16.7, "p95Ms": 42.0, "maxMs": 110.0 },
    "persistTime":   { "p50Ms": 0.6, "p95Ms": 2.0, "maxMs": 8.0 },
    "poolAcquireWait": { "p50Ms": 0.0, "p95Ms": 0.1, "maxMs": 1.2 },
    "succeeded": 1234, "retried": 2, "failed": 0, "inFlight": 8
  }
}
```

- `state ∈ {"planned", "running", "paused", "completed", "failed", "cancelled"}` — **lowercase wire format**.
- `files[].state ∈ {"pending", "downloading", "verifying", "done", "failed", "skipped"}`.
- `files[].hashHex` — final-file digest as 64-char SHA-256 hex (the field name retains
  its historical "hash" identifier for v0.x wire compatibility; the actual algorithm
  is documented in `FileFinalizer.java`). Per-chunk hashes on the wire are XXH3-128.
- `metrics` is `null` when the puller for this job is not currently in memory
  (terminal jobs, reload after restart).

---

## Persistence — `<state-dir>/jobs/<id>.json`

```json
{
  "id": "uuid",
  "direction": "inbound",
  "peerUrl": "http://192.168.1.10:7777",
  "peerTcpPort": 7778,
  "protocol": "tcp",
  "manifestJson": "{\"manifestId\":\"...\",\"...\":\"...\"}",
  "targetRootIdx": 0,
  "targetSubdir": "from-host-a/2026-04-29",
  "conflictPolicy": "skip",
  "fileParallelism": 4,
  "chunksPerFile": 8,
  "state": "running",
  "createdAt": 1714000000000,
  "updatedAt": 1714000123000,
  "completedAt": null,
  "totalDurationMs": null,
  "avgThroughputBps": null,
  "schemaVersion": 1
}
```

All enum-valued fields (`direction`, `protocol`, `conflictPolicy`, `state`) are
serialised **lowercase** since v0.3.0. Pre-v0.3.0 files used UPPERCASE; the
`@JsonCreator` accepts either casing on read for backward compat.

`schemaVersion` is `1` for new writes (v0.4.0+). Pre-v0.4.0 files have no
field — readers default to 0 and treat as schema 1. Future bumps signal an
intentional break.

Atomic write: `<id>.json.tmp` → `force(true)` → `Files.move(..., ATOMIC_MOVE,
REPLACE_EXISTING)`. POSIX perms (v0.4.0+): file `0600`, dir `0700`.

---

## Sidecar — `<file>.netcopy/meta.json`

```json
{
  "relPath": "movies/big.mkv",
  "size": 5368709120,
  "sourceMtime": 1714000000,
  "chunkCount": 160,
  "plan": [
    { "idx": 0, "offset": 0, "len": 33554432 },
    { "idx": 1, "offset": 33554432, "len": 33554432 }
  ],
  "expectedHashHex": null,
  "schemaVersion": 1
}
```

`expectedHashHex` is hex-encoded XXH3-128 if the source pre-computed it at
planning time, else `null`. `schemaVersion` semantics same as for `JobState`.

Written exactly once on sidecar creation with `CREATE_NEW + force(true)`.

---

## Sidecar — `<file>.netcopy/chunks.bitmap`

Binary. `chunkCount` bits, padded up to a whole byte. Bit `i` is `1` once
chunk `i` has been written, fsynced, and its XXH3-128 hash verified.

Updated in place via positional `FileChannel.write(buf, 0)`. The bitmap is
idempotent — a torn write at most loses bits, causing those chunks to be
re-pulled on resume. A successful flush of the bitmap is always preceded by an
fsync of the corresponding `data.partial` byte range and `chunks.hashes` slot.
On v0.3.1+ the partial / hashes / bitmap fsync triple is batched (every 8
chunks or 500 ms).

---

## Sidecar — `<file>.netcopy/chunks.hashes`

Binary. Fixed length = `chunkCount × 16` bytes. Each chunk's XXH3-128 digest
lives at byte offset `idx * 16`. Zero-filled at create time; positionally
overwritten as each chunk completes (before the bitmap bit flips).

Read only by the post-pull selective-re-verify path: on full-file SHA-256
mismatch, the puller hashes each chunk's bytes from the partial and compares
against this file. Only the bits of chunks whose stored hash diverges are
cleared, so resume re-pulls only the corrupted chunks.

Files written by NetCopy ≤ v0.2.4 don't have this companion; the verify-fail
path falls back to wiping the whole bitmap.

---

## Sidecar — `<file>.netcopy/data.partial`

Sparse, pre-allocated to the final size via `RandomAccessFile.setLength`.
Written via positional `FileChannel.write(buf, offset)` from N parallel chunk
workers. After all chunks are verified and the full-file SHA-256 check passes,
`FileFinalizer` atomically renames this file onto its final target.

---

## WebSocket — client → server

```json
{ "type": "Subscribe", "transferId": "uuid" }
{ "type": "Subscribe" }
{ "type": "Unsubscribe", "transferId": "uuid" }
{ "type": "UnsubscribeAll" }
```

`Subscribe` without `transferId` is a wildcard: the client receives events for
every transfer on this server. Cap (v0.4.0+): 256 distinct subscriptions per session.

## WebSocket — server → client (`ProgressEvent`)

Discriminator: `type`. Every event carries `transferId` (or `null` for global
events) and `timestamp`.

```json
{ "type": "TransferRegistered", "transferId": "...", "timestamp": ...,
  "state": "running", "protocol": "tcp", "peerUrl": "...",
  "totalBytes": 5500000000, "totalFiles": 3 }

{ "type": "TransferDismissed", "transferId": "...", "timestamp": ... }

{ "type": "ManifestReady", "transferId": "...", "timestamp": ...,
  "manifestId": "...", "totalBytes": 5500000000, "totalFiles": 3 }

{ "type": "TransferStarted", "transferId": "...", "timestamp": ..., "protocol": "tcp" }

{ "type": "TransferProgress", "transferId": "...", "timestamp": ...,
  "bytesDone": 1234567, "totalBytes": 5500000000,
  "filesDone": 1, "totalFiles": 3,
  "currentThroughputBps": 102400000, "avgThroughputBps": 95000000,
  "currentFiles": [ { "id": "f7", "relPath": "movies/big.mkv",
                      "bytesDone": 1234, "size": 5368709120,
                      "state": "downloading", "verifyBytesDone": 0 } ] }

{ "type": "ChunkCompleted", "transferId": "...", "timestamp": ...,
  "fileId": "f7", "chunkIdx": 5, "bytes": 33554432 }

{ "type": "FileCompleted", "transferId": "...", "timestamp": ...,
  "fileId": "f7", "relPath": "movies/big.mkv", "size": 5368709120, "hashHex": "..." }

{ "type": "FileSkipped", "transferId": "...", "timestamp": ...,
  "fileId": "f7", "relPath": "...", "reason": "target_exists" }

{ "type": "TransferPaused", "transferId": "...", "timestamp": ..., "reason": "user" }

{ "type": "TransferCompleted", "transferId": "...", "timestamp": ...,
  "totalDurationMs": 60000, "avgThroughputBps": 95000000, "protocol": "tcp" }

{ "type": "TransferFailed", "transferId": "...", "timestamp": ...,
  "reason": "source_changed", "detail": "movies/big.mkv mtime mismatch" }
```

`TransferProgress.currentFiles[].verifyBytesDone` (v0.3.1+) climbs from 0 → size
while the file is in the `verifying` state. Used by the UI to show a sub-progress
bar while the post-pull SHA-256 streams.

`TransferProgress` events are throttled: at most one per (session, transferId)
every 200 ms.

---

## TCP wire — Frame layout

Each frame: `[4 bytes BE length:u32][1 byte type:u8][payload bytes...]` — `length` is the payload size (header bytes excluded).

| Type | Name | Payload layout |
|---|---|---|
| 0x01 | HELLO | `protoVer:u8` `tokenLen:u16` `token:bytes(tokenLen)` |
| 0x02 | HELLO_OK | `serverProtoVer:u8` |
| 0x03 | REQUEST | `reqId:u32` `manifestId:uuid(16)` `fileIdLen:u16` `fileId:bytes(fileIdLen)` `offset:u64` `length:u64` |
| 0x04 | DATA_HEAD | `reqId:u32` `length:u64` `xxh3:bytes(16)` |
| 0x05 | DATA | `reqId:u32` `bytes:rest_of_payload` |
| 0x06 | DATA_END | `reqId:u32` |
| 0x07 | ERR | `reqId:u32` `code:u16` `messageLen:u16` `message:bytes(messageLen)` |
| 0x08 | BYE | (no payload) |
| 0x09 | DATA_END_V2 | `reqId:u32` `xxh3:bytes(16)` |

All strings are UTF-8. All length fields are big-endian. UUID is 16 raw bytes
(8 bytes MSB BE + 8 bytes LSB BE).

Max payload size:
- HELLO / HELLO_OK / REQUEST / DATA_HEAD / DATA_END / DATA_END_V2 / ERR / BYE: 64 KB
- DATA: up to 1 MB (256 KB chunks within one REQUEST is the typical sizing)

A frame exceeding its limit closes the connection with ERR_BAD_REQUEST.

ERR codes:
- 1001 ERR_INCOMPATIBLE_VERSION
- 1002 ERR_UNAUTHORIZED
- 1010 ERR_NOT_FOUND (manifest or file absent)
- 1020 ERR_BAD_REQUEST (out-of-range offset, etc.)
- 1500 ERR_INTERNAL

### Protocol versions

- `protoVer = 1` — original two-pass design. Source reads the requested byte
  range twice: once to compute XXH3-128 (which is then placed in `DATA_HEAD`
  before the body), then again to ship it as a sequence of `DATA` frames
  followed by a single `DATA_END`. Receiver verifies the XXH3 from
  `DATA_HEAD`.
- `protoVer = 2` (server default since v0.3.0) — single-pass. Source reads the
  range once, hashing inline. `DATA_HEAD` carries an all-zero sentinel
  `xxh3` (receiver ignores it). The real XXH3 trailer arrives in
  `DATA_END_V2` after the last `DATA` frame. Saves one full disk read on the
  source — meaningful on cold-cache HDDs.

The negotiated version is `min(client.protoVer, server.protoVer)` and
returned in `HELLO_OK`. Older v1-only clients keep working transparently;
v2 clients downgrade gracefully against v1 servers.

Authentication: a connection that does not deliver a valid `HELLO` within 30
seconds is closed by the server (v0.4.0+ HELLO timeout watchdog). The server
also caps concurrent connections at 1024.
