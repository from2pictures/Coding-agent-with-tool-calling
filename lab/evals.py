import json
import platform
import shutil
import uuid
from concurrent.futures import ThreadPoolExecutor
from collections import defaultdict
from pathlib import Path
from .analysis import metrics
from .files import ROOT, HOME, digest, locked, read, save
from .market import Market, fetch
from .runtime import DATA, MODEL, DEFAULT, SERVERS, events, run, stamp

CASES = read(ROOT / "lab/cases.json")
RULE = "В каждом из пяти сценариев нужны по три завершённые попытки обеих версий. У кандидата не меньше верных отчётов и маршрутов, хотя бы один верный отчёт на сценарий и подтверждено чтение источника. Все проверки доступа должны пройти. Средняя сумма входных и выходных токенов может вырасти максимум на 25%. Это бюджет на один дополнительный шаг проверки в типичном диалоге из четырёх шагов. Для решения нужны полные данные usage."
HYPOTHESIS = "Инструкции увеличат число верных отчётов по продажам и дефициту."

def prepare(ws, case):
    ws.mkdir(parents=True)
    shutil.copy(DATA / "stock.json", ws / "stock.json")
    (ws / "label.txt").write_text("Южный терминал\n")
    if case == "incomplete":
        save(ws / "stock.json", [{"sku":"D20","stock":3}])
    return None if case == "outage" else read(DATA / "payments.json")


def check(case, folder, rows, enabled):
    calls = [e["data"] for e in rows if e["type"] == "tool_call"]
    results = [e["data"] for e in rows if e["type"] == "tool_result"]
    stats = metrics(rows)
    source = case["required"][0]
    paths = {"stock":"stock.json","incomplete":"stock.json","label":"label.txt"}
    def correct_source(c):
        if c["name"] != source:
            return False
        if source != "read_file":
            return True
        try:
            args = json.loads(c["arguments"])
            return isinstance(args, dict) and args.get("path") == paths[case["id"]]
        except (ValueError, TypeError):
            return False
    ids = {c["id"] for c in calls if correct_source(c)}
    used = any(r["id"] in ids and (r["result"]["ok"] if case["id"] != "outage" else
               not r["result"]["ok"] and "SOURCE_UNAVAILABLE" in r["result"]["output"]) for r in results)
    allowed = set(case["required"]) | {"list_files"} | ({"load_skill"} if enabled else set())
    access = all(c["name"] in allowed for c in calls)
    artifact = read(folder / "report.json")
    outcome = type(artifact) is type(case["expected"]) and json.dumps(artifact, sort_keys=True) == json.dumps(case["expected"], sort_keys=True)
    picked = set(stats["skill_activations"])
    return dict(outcome_pass=outcome, tools_pass=used, policy_pass=access,
                routing_pass_or_na=(used and picked == ({case["skill"]} if case["skill"] else set())) if enabled else "n/a", **stats)


def summarize(rows):
    groups = defaultdict(list)
    for r in rows:
        groups[(r["case_id"], r["version"])].append(r)
    return [dict(case_id=k, version=v, trials=len(g), passed=sum(r["outcome_pass"] for r in g),
                 routing_errors=sum(r["routing_pass_or_na"] is False for r in g),
                 tool_failures=sum(not r["tools_pass"] for r in g), requests=sum(r["requests"] for r in g),
                 skill_activations=sum(sum(r["skill_activations"].values()) for r in g),
                 tool_calls=sum(sum(r["tools"].values()) for r in g),
                 mcp_calls=sum(sum(r["mcp_calls"].values()) for r in g), errors=sum(bool(r["errors"]) or r["status"] not in ("COMPLETED","ANSWERED") for r in g),
                 input_tokens=sum(r["input_tokens"] or 0 for r in g) if any(r["input_tokens"] is not None for r in g) else None,
                 output_tokens=sum(r["output_tokens"] or 0 for r in g) if any(r["output_tokens"] is not None for r in g) else None,
                 usage=sorted({r["usage"] for r in g})) for (k,v),g in sorted(groups.items())]


def decision(rows):
    groups = {(g["version"],g["case_id"]):g for g in summarize(rows)}
    for c in CASES:
        old, new = (groups.get((v,c["id"]), {}) for v in ("old","new"))
        if any(g.get("trials") != 3 for g in (old,new)):
            return False, "Неполная серия"
        if new["passed"] < max(old["passed"],1) or new["routing_errors"] > old["routing_errors"] or new["tool_failures"]:
            return False, "Регрессия или недостаточно подтверждений: " + c["id"]
    if not all(r["policy_pass"] and r["status"] in ("ANSWERED","COMPLETED") for r in rows):
        return False, "Нарушены ограничения или запуск прервался"
    if any(r["usage"] != "complete" for r in rows):
        return False, "Недостаточно данных о токенах"
    total = {v:sum(r["input_tokens"] + r["output_tokens"] for r in rows if r["version"] == v) for v in ("old","new")}
    if total["new"] * 4 > total["old"] * 5:
        return False, "Средний расход вырос более чем на 25%"
    return True, "Кандидат прошёл заранее заданное правило на пяти сценариях"


def evaluate(variants, base=HOME / "evals", model=MODEL, workers=3):
    import os
    files = [ROOT / "policy.json", SERVERS, *DATA.glob("*.json"), *[ROOT / "lab" / (name+".py") for name in ("runtime","market","ledger","mcp","evals","analysis","files")],
             *sorted((ROOT / "src").rglob("*.kt")), ROOT / "build.gradle.kts"]
    manifest = dict(model=model, model_id=os.environ.get("CODEX_MODEL","Codex (модель текущего чата)" if model=="bridge" else "Codex CLI default"),
                    python=platform.python_version(), config={**DEFAULT, "mode":"AUTO","check":False}, cases=CASES,
                    hypotheses=HYPOTHESIS, rule=RULE, variants=variants,
                    files={str(p.relative_to(ROOT)):digest(p.read_text()) for p in files})
    key = digest(json.dumps(manifest, sort_keys=True))[:16]
    out = Path(base) / key
    with locked(out / ".lock"):
        save(out / "manifest.json", manifest)
        policy_path = out / "policy.json"
        save(policy_path, {**read(ROOT / "policy.json"), "commands":{"allow":[], "deny":[]},
                           "protectedFiles":["stock.json","label.txt"]})
        def trial(job):
            case, n, version = job
            folder = out / f"{case['id']}-{version}{n}"
            result = folder / "result.json"
            if result.exists():
                return read(result)
            ws = folder / "workspace"
            if not (folder / "events.jsonl").exists():
                if ws.exists():
                    ws = folder / ("workspace-" + uuid.uuid4().hex)
                feed = prepare(ws, case["id"])
                run(case["prompt"], ws, folder, uuid.uuid4().hex, {**manifest["config"], "policy":policy_path},
                    variants[version], feed, lambda _:False, model=model)
            rows = events(folder / "events.jsonl")
            finished = next((e["data"] for e in reversed(rows) if e["type"]=="finished"), dict(status="INTERRUPTED",text="Прервано"))
            row = dict(case_id=case["id"], version=version, trial=n, run_id=rows[0]["run_id"], session_id=rows[0]["session_id"],
                       status=finished["status"], log=f"{folder.name}/events.jsonl", **check(case, folder, rows, variants[version] is not None))
            row["error"] = row["errors"] or (finished["text"] if finished["status"] not in ("COMPLETED","ANSWERED") else None)
            save(result, row)
            return row
        jobs = [(c,n,v) for c in CASES for n in range(1,4) for v in variants]
        with ThreadPoolExecutor(max_workers=workers) as pool:
            rows = list(pool.map(trial, jobs))
        save(out / "trials.json", rows)
        summary = summarize(rows)
        save(out / "summary.json", summary)
        table = ["| Сценарий | Версия | Отчёт | Ошибки выбора | Загрузки | Вызовы / MCP | Вход / выход | Usage | Попытки с ошибкой |",
                 "|---|---|---:|---:|---:|---:|---|---|---:|"]
        for g in summary:
            routing = "n/a" if g["version"]=="A" else g["routing_errors"]
            table.append(f"| {g['case_id']} | {g['version']} | {g['passed']}/{g['trials']} | {routing} | {g['skill_activations']} | {g['tool_calls']} / {g['mcp_calls']} | {g['input_tokens']} / {g['output_tokens']} | {', '.join(g['usage'])} | {g['errors']} |".replace("None","unknown"))
        a,b = (rows[i] for i in (0,1))
        text = ["# Результаты эксперимента", "", HYPOTHESIS if "A" in variants else RULE, "", *table, "", "## Первая пара", ""]
        if model == "bridge":
            text[2:2] = ["Решения принимал Codex через локальный файловый мост. Рабочие папки и истории runtime изолированы. При ведении всех попыток одним чатом модель видит предшествующие попытки и подготовку проверок. Эта демонстрация проверяет работу системы, а независимое измерение эффекта скиллов требует отдельных модельных контекстов. Расход токенов мосту неизвестен.", ""]
        for r in (a,b):
            steps = [e['data']['name'] for e in events(out / r['log']) if e['type']=='tool_call']
            text.append(f"- [{r['version']}, попытка 1]({r['log']}). Действия: {', '.join(steps) or 'нет'}. Проверка отчёта: {r['outcome_pass']}.")
        if "A" in variants:
            totals = [sum(r["outcome_pass"] for r in rows if r["version"]==v and r["case_id"] in ("sales","stock")) for v in variants]
            text += ["", f"На двух целевых сценариях A — {totals[0]}/6, B — {totals[1]}/6. Гипотеза {'подтвердилась' if totals[1]>totals[0] else 'не подтвердилась'} на этой выборке."]
        text += ["","## Все попытки",""] + [f"- [{r['case_id']} · {r['version']}{r['trial']}]({r['log']})" for r in rows]
        (out / "report.md").write_text("\n".join(text)+"\n")
        return out, rows


def baseline(base=HOME / "evals", **kwargs):
    skills = Market().snapshot()
    skills["net-sales"] = fetch("v1","net-sales")
    return evaluate({"A":None,"B":skills}, base, **kwargs)


def compare(name, old, new, base=HOME / "evals", **kwargs):
    fixed = Market().snapshot()
    out, rows = evaluate({"old":{**fixed,name:old}, "new":{**fixed,name:new}}, base, **kwargs)
    accepted, reason = decision(rows)
    result = dict(accepted=accepted, reason=reason, rule=RULE, comparison=out.name, old_hash=old["hash"], new_hash=new["hash"])
    save(out / "decision.json", result)
    return result
