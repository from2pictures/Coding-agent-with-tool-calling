from itertools import product
from .evals import check, decision, summarize
from .files import read
from .runtime import events


def verify(folder):
    manifest = read(folder / "manifest.json")
    trials = read(folder / "trials.json")
    cases = {case["id"]: case for case in manifest["cases"]}
    versions = manifest["variants"]
    expected = set(product(cases, versions, range(1, 4)))
    run_ids = set()
    for trial in trials:
        case, version, number = (trial[k] for k in ("case_id", "version", "trial"))
        expected.remove((case, version, number))
        path = folder / f"{case}-{version}{number}"
        rows = events(path / "events.jsonl")
        if not rows or trial["run_id"] in run_ids or trial["log"] != f"{path.name}/events.jsonl":
            raise ValueError(f"Нарушена связь запуска с журналом в {path.name}")
        if len({e["id"] for e in rows}) != len(rows) or any(
                e["run_id"] != trial["run_id"] or e["session_id"] != trial["session_id"] for e in rows):
            raise ValueError(f"Расходятся идентификаторы событий в {path.name}")
        last = next((e["data"] for e in reversed(rows) if e["type"] == "finished"), {"status":"INTERRUPTED"})
        if last["status"] != trial["status"]:
            raise ValueError(f"Статус расходится с журналом в {path.name}")
        run_ids.add(trial["run_id"])
        checked = check(cases[case], path, rows, versions[version] is not None)
        if read(path / "result.json") != trial or any(trial[k] != value for k, value in checked.items()):
            raise ValueError(f"Отчёт или метрики расходятся с журналом в {path.name}")
    if expected or summarize(trials) != read(folder / "summary.json"):
        raise ValueError("Неполная серия или повреждена сводка")
    if "old" in versions:
        accepted, reason = decision(trials)
        saved = read(folder / "decision.json")
        if not saved or (accepted, reason) != (saved["accepted"], saved["reason"]):
            raise ValueError("Решение об обновлении расходится с результатами")
    return len(trials)
