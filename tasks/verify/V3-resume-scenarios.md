# V3 — Verification: Resume scenarios (integration test)

## Когда запускать

После T4.1 (TransferEngine + ResumeManager).

## Сценарии

1. **Network drop**: во время передачи 1 GB файла — заблокировать соединение на 30 сек, потом разблокировать. Передача paused → resumes автоматически. Финальный hash совпадает.
2. **App restart**: kill -9 receiver-а в середине передачи. Перезапуск, проверка resume. Финальный hash совпадает.
3. **Source mtime change**: между manifest-ом и resume — изменили файл на источнике. Receiver помечает file failed reason `source_changed`. Остальные файлы продолжают.
4. **Cancel**: cancel в середине передачи. Sidecar остаётся, partial есть. Manual restart той же transfer = resume.

## Создаваемые файлы

- `src/test/java/dev/netcopy/integration/ResumeScenariosIT.java` (failsafe profile `mvn -P integration verify`)
- `tasks/verify/V3-report.md` — результаты

## Acceptance criteria

- [ ] Все 4 сценария проходят
- [ ] xxh3 итогового файла совпадает с source во всех успешных сценариях
- [ ] Source-changed scenario оставляет sidecar в failed state, не вмешиваясь в другие файлы
