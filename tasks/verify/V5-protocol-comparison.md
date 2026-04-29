# V5 — Protocol comparison (HTTP vs TCP)

## Когда запускать

После V4 успех.

## Что делать

Запустить sustained-передачи на разных sample data:
- 1 файл 1 GB
- 100 файлов по 1 MB
- 1 файл 5 GB
- mixed: дерево с 50 small + 5 large

Каждый scenario × оба протокола. Записать avg throughput, total duration. В идеале — с разными уровнями chunksPerFile (4, 8, 16) для большого файла.

## Создаваемые файлы

- `tasks/verify/V5-report.md` — таблица результатов
- (опционально) обновить `README.md` секцию «HTTP vs TCP» (через тимлида, не сам)

## Acceptance criteria

- [ ] Таблица в формате markdown с avg throughput для каждого сценария × протокол
- [ ] Воспроизводимый скрипт для запуска benchmark
- [ ] Краткие выводы (когда HTTP лучше / TCP лучше / ничья)
