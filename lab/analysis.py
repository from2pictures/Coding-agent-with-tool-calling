import json
from collections import Counter, defaultdict


def mcp_result(event):
    if event["type"] != "tool_result" or not event["data"]["name"].startswith("mcp__"):
        return False
    result = event["data"]["result"]
    return result["ok"] or not result["output"].startswith(("Rejected:", "Permission denied:", "Protocol error:"))


def metrics(rows):
    types = Counter(e["type"] for e in rows)
    def frequency(kind):
        return Counter(e["data"]["name"] for e in rows if e["type"] == kind)
    tools = frequency("tool_call")
    dispatched = {e["run_id"] for e in rows if e["type"] == "mcp_call"}
    mcp = frequency("mcp_call")
    mcp.update(e["data"]["name"] for e in rows if mcp_result(e) and e.get("run_id") not in dispatched)
    usage = [e["data"] for e in rows if e["type"] == "usage"]
    skills = frequency("skill_loaded")
    def tokens(key):
        vals = [u[key] for u in usage if key in u]
        return sum(vals) if vals else None
    complete = bool(usage) and len(usage) == types["model_call"] and all("input_tokens" in u and "output_tokens" in u for u in usage)
    return dict(requests=types["model_call"], usage_received=sum(bool(u) for u in usage),
                input_tokens=tokens("input_tokens"), output_tokens=tokens("output_tokens"),
                cached_input_tokens=tokens("cached_input_tokens"),
                usage="complete" if complete else "partial" if any(usage) else "unknown", skill_activations=skills,
                unique_skills=len(skills), tools=tools, unique_tools=len(tools),
                mcp_calls=dict(mcp),
                errors=[e["data"]["result"]["output"] for e in rows if e["type"] == "tool_result" and not e["data"]["result"]["ok"]])


def doctor(rows):
    by_run = defaultdict(list)
    for e in rows:
        by_run[e["run_id"]].append(e)
    findings = []
    for run, group in by_run.items():
        errors, loads = defaultdict(list), []
        for e in group:
            d = e["data"]
            if e["type"] == "skill_loaded":
                loads.append(e)
            if e["type"] == "tool_result" and not d["result"]["ok"]:
                errors[(d["name"], d["result"]["output"])].append(e)
        def finding(items, meaning, change):
            findings.append(dict(run_id=run, events=[e["id"] for e in items], count=len(items), interpretation=meaning, suggestion=change))
        for (tool, error), items in errors.items():
            if len(items) >= 2:
                finding(items, f"{tool} вернул одинаковую ошибку {len(items)} раза: {error}", "После повторной ошибки проверь аргументы и доступность источника.")
        for e in loads:
            after = group[group.index(e)+1:]
            if any(x["type"] == "finished" for x in after) and not any(x["type"] == "tool_call" and x["data"]["name"] not in ("load_skill","finish_task","submit_plan") for x in after):
                finding([e, after[-1]], "После загрузки инструкции до конца запуска не наблюдалось предметных вызовов. Данные могли быть получены раньше.", "Сверь порядок загрузки скилла и чтения источника с инструкцией.")
        for e in group:
            if mcp_result(e) and not e["data"]["result"]["ok"]:
                finding([e], f"Источник вернул ошибку при вызове {e['data']['name']}.", "Проверь доступность источника по журналу MCP и повтори запрос после восстановления.")
    return dict(session=metrics(rows), runs={k:metrics(v) for k,v in by_run.items()}, findings=findings,
                doctor_usage=dict(requests=0, input_tokens=0, output_tokens=0),
                limitation="Правила используют наблюдаемые события. Расход на отдельное действие неизвестен.")
