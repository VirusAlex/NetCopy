# V2 — Verification: REST + TCP контрактные тесты

## Когда запускать

После T2.2 + T2.3 + T2.4.

## Что делать

1. Прочитать `tasks/contracts/data-formats.md` — все REST + TCP схемы.
2. Написать contract tests:
   - REST: для каждого endpoint — позитив + edge cases (path traversal, large bodies, malformed JSON, отсутствующие поля).
   - TCP: round-trip всех типов фреймов через реальный socket pair (через FrameCodec).
3. Если расхождение между реализацией и data-formats.md — записать в `tasks/verify/V2-report.md`.

## Создаваемые файлы

- `src/test/java/dev/netcopy/server/RestContractTest.java`
- `src/test/java/dev/netcopy/server/tcp/TcpContractTest.java`
- (опционально) `tasks/verify/V2-report.md`

## Acceptance criteria

- [ ] Все endpoints протестированы под формат из data-formats.md
- [ ] Все frame types — round-trip через socket
- [ ] Несовпадения с data-formats.md задокументированы в report.md (тимлид решает: править реализацию или контракт)
