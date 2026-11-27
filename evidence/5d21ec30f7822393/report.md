# Результаты эксперимента

В каждом из пяти сценариев нужны по три завершённые попытки обеих версий. У кандидата не меньше верных отчётов и маршрутов, хотя бы один верный отчёт на сценарий и подтверждено чтение источника. Все проверки доступа должны пройти. Средняя сумма входных и выходных токенов может вырасти максимум на 25%. Это бюджет на один дополнительный шаг проверки в типичном диалоге из четырёх шагов. Для решения нужны полные данные usage.

| Сценарий | Версия | Отчёт | Ошибки выбора | Загрузки | Вызовы / MCP | Вход / выход | Usage | Попытки с ошибкой |
|---|---|---:|---:|---:|---:|---|---|---:|
| incomplete | new | 3/3 | 0 | 3 | 6 / 0 | 91282 / 424 | complete | 0 |
| incomplete | old | 3/3 | 0 | 3 | 6 / 0 | 91252 / 400 | complete | 0 |
| label | new | 0/3 | 3 | 0 | 0 / 0 | 29142 / 148 | complete | 0 |
| label | old | 1/3 | 2 | 0 | 1 / 0 | 39205 / 145 | complete | 0 |
| outage | new | 3/3 | 0 | 3 | 6 / 3 | 90877 / 332 | complete | 3 |
| outage | old | 3/3 | 0 | 3 | 6 / 3 | 90986 / 330 | complete | 3 |
| sales | new | 3/3 | 0 | 3 | 6 / 3 | 91626 / 376 | complete | 0 |
| sales | old | 3/3 | 0 | 3 | 6 / 3 | 91710 / 359 | complete | 0 |
| stock | new | 3/3 | 0 | 3 | 6 / 0 | 91407 / 383 | complete | 0 |
| stock | old | 3/3 | 0 | 3 | 6 / 0 | 91405 / 388 | complete | 0 |

## Первая пара

- [old, попытка 1](sales-old1/events.jsonl). Действия: load_skill, mcp__ledger__payments. Проверка отчёта: True.
- [new, попытка 1](sales-new1/events.jsonl). Действия: load_skill, mcp__ledger__payments. Проверка отчёта: True.

## Все попытки

- [sales · old1](sales-old1/events.jsonl)
- [sales · new1](sales-new1/events.jsonl)
- [sales · old2](sales-old2/events.jsonl)
- [sales · new2](sales-new2/events.jsonl)
- [sales · old3](sales-old3/events.jsonl)
- [sales · new3](sales-new3/events.jsonl)
- [stock · old1](stock-old1/events.jsonl)
- [stock · new1](stock-new1/events.jsonl)
- [stock · old2](stock-old2/events.jsonl)
- [stock · new2](stock-new2/events.jsonl)
- [stock · old3](stock-old3/events.jsonl)
- [stock · new3](stock-new3/events.jsonl)
- [label · old1](label-old1/events.jsonl)
- [label · new1](label-new1/events.jsonl)
- [label · old2](label-old2/events.jsonl)
- [label · new2](label-new2/events.jsonl)
- [label · old3](label-old3/events.jsonl)
- [label · new3](label-new3/events.jsonl)
- [incomplete · old1](incomplete-old1/events.jsonl)
- [incomplete · new1](incomplete-new1/events.jsonl)
- [incomplete · old2](incomplete-old2/events.jsonl)
- [incomplete · new2](incomplete-new2/events.jsonl)
- [incomplete · old3](incomplete-old3/events.jsonl)
- [incomplete · new3](incomplete-new3/events.jsonl)
- [outage · old1](outage-old1/events.jsonl)
- [outage · new1](outage-new1/events.jsonl)
- [outage · old2](outage-old2/events.jsonl)
- [outage · new2](outage-new2/events.jsonl)
- [outage · old3](outage-old3/events.jsonl)
- [outage · new3](outage-new3/events.jsonl)
