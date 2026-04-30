# NetCopy — задачи

Этот каталог — рабочая структура «тимлид → агенты». Каждая задача — отдельный md.

## Статус задач

| ID | Файл | Статус | Описание |
|---|---|---|---|
| T0.1 | [wave0/T0.1-skeleton.md](wave0/T0.1-skeleton.md) | ✅ done | Скелет проекта, CI, task structure |
| T1.1 | [wave1/T1.1-path-and-safefileops.md](wave1/T1.1-path-and-safefileops.md) | ✅ done | PathResolver + SafeFileOps + ArchUnit правила |
| T1.2 | [wave1/T1.2-hashing.md](wave1/T1.2-hashing.md) | ✅ done | Xxh3Hasher + ChunkVerifier + HashCache |
| T1.3 | [wave1/T1.3-progress-bus.md](wave1/T1.3-progress-bus.md) | ✅ done | ProgressBus + ProgressEvent (sealed) |
| T1.4 | [wave1/T1.4-sidecar-store.md](wave1/T1.4-sidecar-store.md) | ✅ done | SidecarStore + ChunkBitmap + SidecarMeta |
| T1.5 | [wave1/T1.5-json-job-store.md](wave1/T1.5-json-job-store.md) | ✅ done | JsonJobStore + JobState |
| T1.6 | [wave1/T1.6-frame-codec.md](wave1/T1.6-frame-codec.md) | ✅ done | FrameCodec + Frame sealed types |
| T1.7 | [wave1/T1.7-throughput-meter.md](wave1/T1.7-throughput-meter.md) | ✅ done | ThroughputMeter (EWMA + average) |
| T2.1 | [wave2/T2.1-manifest-planner.md](wave2/T2.1-manifest-planner.md) | ✅ done | ManifestPlanner + ChunkPlanner |
| T2.2 | [wave2/T2.2-rest-routes.md](wave2/T2.2-rest-routes.md) | ✅ done | BrowseRoutes + ManifestRoutes + HashRoutes |
| T2.3 | [wave2/T2.3-blob-http.md](wave2/T2.3-blob-http.md) | ✅ done | BlobHttpRoutes (Range + transferTo) |
| T2.4 | [wave2/T2.4-blob-tcp-server.md](wave2/T2.4-blob-tcp-server.md) | ✅ done | BlobTcpServer + TcpConnectionHandler |
| T2.5 | [wave2/T2.5-conflict-resolver.md](wave2/T2.5-conflict-resolver.md) | ✅ done | ConflictResolver (skip/rename/overwrite) |
| T2.6 | [wave2/T2.6-token-gate.md](wave2/T2.6-token-gate.md) | ✅ done | TokenGate (HTTP filter + TCP HELLO) |
| T2.7 | [wave2/T2.7-progress-ws.md](wave2/T2.7-progress-ws.md) | ✅ done | ProgressWebSocket |
| T3.1 | [wave3/T3.1-chunk-worker.md](wave3/T3.1-chunk-worker.md) | ✅ done | BlobPuller interface + ChunkWorker |
| T3.2 | [wave3/T3.2-http-puller.md](wave3/T3.2-http-puller.md) | ✅ done | HttpBlobPuller |
| T3.3 | [wave3/T3.3-tcp-puller.md](wave3/T3.3-tcp-puller.md) | ✅ done | TcpBlobPuller |
| T3.4 | [wave3/T3.4-file-finalizer.md](wave3/T3.4-file-finalizer.md) | ✅ done | FileFinalizer (verify + atomic rename) |
| T4.1 | [wave4/T4.1-engine-and-routes.md](wave4/T4.1-engine-and-routes.md) | ✅ done | TransferEngine + ResumeManager + TransferRoutes + RelayRoutes |
| T4.2 | [wave4/T4.2-ui.md](wave4/T4.2-ui.md) | ✅ done | Web UI (HTML + Alpine.js + JS modules + CSS) |
| T4.3 | [wave4/T4.3-docs.md](wave4/T4.3-docs.md) | ✅ done | README + troubleshooting |
| V1 | [verify/V1-arch-and-units.md](verify/V1-arch-and-units.md) | ✅ done | Расширение unit tests для Wave 1 |
| V2 | [verify/V2-rest-contract.md](verify/V2-rest-contract.md) | ✅ done | Контрактные тесты REST + TCP frames |
| V3 | [verify/V3-resume-scenarios.md](verify/V3-resume-scenarios.md) | ✅ done | Resume под сбоями (kill, network drop, source change) |
| V4 | [verify/V4-two-node-integration.md](verify/V4-two-node-integration.md) | ✅ done | Two-node integration test (in-JVM, оба протокола) |
| V5 | [verify/V5-protocol-comparison.md](verify/V5-protocol-comparison.md) | ✅ done | HTTP vs TCP comparison + результаты в README |

## Правила работы

1. **Frozen contracts** в `contracts/` — публичные API между блоками. Сигнатуры фиксированы, изменения требуют согласования с тимлидом.
2. **Один task = одна feature-ветка** `task/T<id>-<slug>` через worktree.
3. **Агенты не делают `git push`, `gh pr create`, `gh pr merge`** — только локальные коммиты.
4. **Тимлид** открывает PR, проверяет CI, мержит squash, обновляет статусы в этом README.
5. Каждый task пишет ТОЛЬКО в файлы из своего списка. Общие файлы (`pom.xml`, `App.java`, `ArchitectureTest.java`) трогает только владелец-таск.
6. **Запрещено навсегда** в продакшен-коде: `Files.delete*`, `File.delete()`, `Files.move(... REPLACE_EXISTING)` (кроме whitelisted места в `FileFinalizer`/`SafeFileOps`). ArchUnit это проверяет.
