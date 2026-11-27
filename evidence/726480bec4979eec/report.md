# Результаты эксперимента

Инструкции увеличат число верных отчётов по продажам и дефициту.

| Сценарий | Версия | Отчёт | Ошибки выбора | Загрузки | Вызовы / MCP | Вход / выход | Usage | Попытки с ошибкой |
|---|---|---:|---:|---:|---:|---|---|---:|
| incomplete | A | 0/3 | n/a | 0 | 3 / 0 | 58591 / 235 | complete | 0 |
| incomplete | B | 3/3 | 0 | 3 | 6 / 0 | 91220 / 390 | complete | 0 |
| label | A | 0/3 | n/a | 0 | 0 / 0 | 28639 / 105 | complete | 0 |
| label | B | 3/3 | 0 | 0 | 3 / 0 | 59330 / 342 | complete | 0 |
| outage | A | 3/3 | n/a | 0 | 3 / 3 | 58307 / 189 | complete | 3 |
| outage | B | 3/3 | 0 | 3 | 6 / 3 | 90951 / 313 | complete | 3 |
| sales | A | 3/3 | n/a | 0 | 3 / 3 | 58971 / 212 | complete | 0 |
| sales | B | 3/3 | 0 | 3 | 6 / 3 | 91715 / 369 | complete | 0 |
| stock | A | 3/3 | n/a | 0 | 3 / 0 | 58788 / 245 | complete | 0 |
| stock | B | 3/3 | 0 | 3 | 6 / 0 | 91364 / 366 | complete | 0 |

## Первая пара

- [A, попытка 1](sales-A1/events.jsonl). Действия: mcp__ledger__payments. Проверка отчёта: True.
- [B, попытка 1](sales-B1/events.jsonl). Действия: load_skill, mcp__ledger__payments. Проверка отчёта: True.

На двух целевых сценариях A — 6/6, B — 6/6. Гипотеза не подтвердилась на этой выборке.

## Все попытки

- [sales · A1](sales-A1/events.jsonl)
- [sales · B1](sales-B1/events.jsonl)
- [sales · A2](sales-A2/events.jsonl)
- [sales · B2](sales-B2/events.jsonl)
- [sales · A3](sales-A3/events.jsonl)
- [sales · B3](sales-B3/events.jsonl)
- [stock · A1](stock-A1/events.jsonl)
- [stock · B1](stock-B1/events.jsonl)
- [stock · A2](stock-A2/events.jsonl)
- [stock · B2](stock-B2/events.jsonl)
- [stock · A3](stock-A3/events.jsonl)
- [stock · B3](stock-B3/events.jsonl)
- [label · A1](label-A1/events.jsonl)
- [label · B1](label-B1/events.jsonl)
- [label · A2](label-A2/events.jsonl)
- [label · B2](label-B2/events.jsonl)
- [label · A3](label-A3/events.jsonl)
- [label · B3](label-B3/events.jsonl)
- [incomplete · A1](incomplete-A1/events.jsonl)
- [incomplete · B1](incomplete-B1/events.jsonl)
- [incomplete · A2](incomplete-A2/events.jsonl)
- [incomplete · B2](incomplete-B2/events.jsonl)
- [incomplete · A3](incomplete-A3/events.jsonl)
- [incomplete · B3](incomplete-B3/events.jsonl)
- [outage · A1](outage-A1/events.jsonl)
- [outage · B1](outage-B1/events.jsonl)
- [outage · A2](outage-A2/events.jsonl)
- [outage · B2](outage-B2/events.jsonl)
- [outage · A3](outage-A3/events.jsonl)
- [outage · B3](outage-B3/events.jsonl)
