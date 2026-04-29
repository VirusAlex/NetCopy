# V1 — Verification: расширение unit tests для Wave 1

## Роль

Verifier-агент. **Только пишет тесты и репортит проблемы**, не правит код.

## Когда запускать

После каждой завершённой задачи Wave 1 (T1.1—T1.7). Можно в фоне (`run_in_background: true`).

## Что делать

1. Прочитать код реализации задачи.
2. Найти edge-cases которые автор не покрыл:
   - Concurrent access scenarios
   - Boundary values (empty, null, max)
   - I/O errors (closed channel, non-existent files)
   - Encoding issues (UTF-8 non-ASCII)
3. Дописать тесты в существующий test-class задачи (не создавать новых файлов).
4. Если найден баг — НЕ править код. Создать `tasks/verify/V1-report.md` (или дополнить существующий) с описанием бага и тимлид сформирует fix-task.

## Создаваемые/изменяемые файлы

- Расширения тестов в test-классах задач (тимлид merge-ит как часть верификации).
- `tasks/verify/V1-report.md` — список найденных проблем с указанием задачи и описанием.

## Acceptance criteria

- [ ] Тесты добавлены, все зелёные
- [ ] Code coverage в целевых классах > 80% (jacoco опционально)
- [ ] Если найдены проблемы — V1-report.md содержит ясные описания
