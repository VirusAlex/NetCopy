# Data formats — JSON-схемы

Все REST-payload-ы и persisted JSON-файлы используют эти структуры. Изменения требуют согласования с тимлидом.

---

## REST — `POST /api/manifest`

Request:
```json
{
  "rootIdx": 0,
  "paths": ["movies/big.mkv", "docs/"]
}
```

Response (`Manifest`):
```json
{
  "manifestId": "9f6a2c8e-...",
  "rootIdx": 0,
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

`type ∈ {"file", "dir", "symlink"}`. Только `file` имеет `size`/`mtime`/`chunks`. Только `symlink` имеет `target`.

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
  ]
}
```

---

## REST — `POST /api/transfers`

Request:
```json
{
  "sourcePeerUrl": "http://192.168.1.10:7777",
  "sourcePeerToken": "github_pat_xxx_or_netcopy_token",
  "sourcePeerTcpPort": 7778,
  "manifestId": "9f6a2c8e-...",
  "protocol": "tcp",
  "targetRootIdx": 0,
  "targetSubdir": "from-deb1/2026-04-29",
  "conflictPolicy": "skip",
  "parallelism": { "files": 4, "chunksPerFile": 8 }
}
```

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
      "bytesDone": 1234567, "state": "downloading", "hash": null }
  ]
}
```

`state ∈ {"planned","running","paused","completed","failed","cancelled"}`
`files[].state ∈ {"pending","downloading","verifying","done","failed","skipped"}`

---

## Persistence — `<state-dir>/jobs/<id>.json`

```json
{
  "id": "uuid",
  "direction": "INBOUND",
  "peerUrl": "http://192.168.1.10:7777",
  "peerTcpPort": 7778,
  "protocol": "TCP",
  "manifestJson": "{...full manifest as a string...}",
  "targetRootIdx": 0,
  "targetSubdir": "from-deb1/2026-04-29",
  "conflictPolicy": "SKIP",
  "fileParallelism": 4,
  "chunksPerFile": 8,
  "state": "RUNNING",
  "createdAt": 1714000000000,
  "updatedAt": 1714000123000,
  "completedAt": null,
  "totalDurationMs": null,
  "avgThroughputBps": null
}
```

Atomic write: `<id>.json.tmp` → fsync → `rename(<id>.json.tmp, <id>.json)`.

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
  "expectedHashHex": null
}
```

---

## Sidecar — `<file>.netcopy/chunks.bitmap`

Бинарный формат. `chunkCount` бит, padded до байта. Bit i = 1 если chunk[i] завершён и hash проверен.

Атомарная запись: `chunks.bitmap.tmp` → fsync → `rename(chunks.bitmap.tmp, chunks.bitmap)`. Можно делать batch update раз в 100 мс или после fsync chunk-байтов в `data.partial`, что наступит раньше.

---

## WebSocket — клиент → сервер

```json
{ "type": "Subscribe", "transferId": "uuid" }
{ "type": "Unsubscribe", "transferId": "uuid" }
{ "type": "UnsubscribeAll" }
```

## WebSocket — сервер → клиент (`ProgressEvent`)

Дискриминатор — `type`. Все события включают `transferId` и `timestamp`.

```json
{ "type": "ManifestReady", "transferId": "...", "timestamp": 1714000001234,
  "manifestId": "...", "totalBytes": 5500000000, "totalFiles": 3 }

{ "type": "TransferStarted", "transferId": "...", "timestamp": ..., "protocol": "tcp" }

{ "type": "TransferProgress", "transferId": "...", "timestamp": ...,
  "bytesDone": 1234567, "totalBytes": 5500000000,
  "filesDone": 1, "totalFiles": 3,
  "currentThroughputBps": 102400000, "avgThroughputBps": 95000000,
  "currentFiles": [ { "fileId": "f7", "relPath": "movies/big.mkv", "bytesDone": 1234, "size": 5368709120 } ] }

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

---

## TCP wire — Frame layout

Каждый frame: `[4 байта BE length:u32][1 байт type:u8][payload bytes...]` — `length` — длина payload (без header-а).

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

Все строки — UTF-8. Все длины — Big-Endian. UUID — 16 байт raw (8 байт MSB BE + 8 байт LSB BE).

Max payload size:
- HELLO/HELLO_OK/REQUEST/DATA_HEAD/DATA_END/ERR/BYE: 64 KB
- DATA: до 1 MB (рекомендуется 256 KB чанки внутри одного REQUEST)

Если frame превышает лимит — closing connection с ERR_BAD_REQUEST.

Codes для ERR:
- 1001 ERR_INCOMPATIBLE_VERSION
- 1002 ERR_UNAUTHORIZED
- 1010 ERR_NOT_FOUND (manifest или file нет)
- 1020 ERR_BAD_REQUEST (out-of-range offset, etc.)
- 1500 ERR_INTERNAL

Protocol version: текущая = 1.
