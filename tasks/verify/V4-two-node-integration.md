# V4 — Two-node integration test

## Когда запускать

После T4.1 + T4.2.

## Что делать

Запустить два экземпляра приложения в одной JVM на разных портах + разных TCP-портах. Создать sample tree (1 small + 1 large + 1 dir с 100 small files + 1 symlink). Передать дерево из node A в node B обоими протоколами (HTTP, TCP). Проверить полное равенство деревьев по xxh3sum.

## Создаваемые файлы

- `src/test/java/dev/netcopy/integration/TwoNodeIT.java`
- `tasks/verify/V4-report.md`

## Acceptance criteria

- [ ] HTTP-протокол: дерево передано, xxh3 совпадает
- [ ] TCP-протокол: дерево передано, xxh3 совпадает
- [ ] Обе передачи отображают throughput в `TransferCompleted` event
- [ ] Никаких leak-ов: после shutdown нет partial-папок (для completed transfers)
- [ ] Все sidecar-папки очищены
