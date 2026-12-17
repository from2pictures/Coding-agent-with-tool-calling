import json
import os
import re
import subprocess
import time
import uuid
from datetime import datetime, timezone
from functools import partial
from .files import HOME, ROOT, read, save
from .mcp import request

DEFAULT = dict(source="v1", check=True, auto_update=False, disabled=[], servers=["ledger"], plan=False, mode="SAFE")
SERVERS = ROOT / "lab/servers.json"
DATA = ROOT / "lab/data"
MODEL = os.environ.get("LAB_MODEL", "codex")


def settings():
    return {**DEFAULT, **read(HOME / "settings.json", {})}


def stamp():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def scrub(value):
    text = json.dumps(value, ensure_ascii=False)
    for key in ("CODEX_API_KEY", "OPENAI_API_KEY"):
        secret = os.environ.get(key)
        if secret:
            text = text.replace(json.dumps(secret, ensure_ascii=False)[1:-1], "[скрыто]")
    return json.loads(re.sub(r"(?:sk-[A-Za-z0-9_-]{12,}|Bearer [A-Za-z0-9._~-]{12,})", "[скрыто]", text))


def events(path):
    return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []


def event_log(path, session, run, notify=lambda e: None):
    path.parent.mkdir(parents=True, exist_ok=True)
    def emit(kind, data):
        row = dict(id=uuid.uuid4().hex, time=stamp(), session_id=session, run_id=run, type=kind, data=scrub(data))
        with path.open("a") as out:
            out.write(json.dumps(row, ensure_ascii=False) + "\n")
        notify(row)
    return emit


def bridge(frame, run):
    box = HOME / "bridge" / run
    request_id = uuid.uuid4().hex
    answer = box / (request_id + ".answer.json")
    prompt = box / (request_id + ".request.json")
    save(prompt, frame)
    try:
        until = time.monotonic() + 600
        while time.monotonic() < until:
            if answer.exists():
                reply = read(answer)
                return dict(role="assistant", content=reply.get("content", ""), calls=[
                    dict(id=f"{request_id}-{i}", name=c["name"], arguments=json.dumps(c["arguments"], ensure_ascii=False))
                    for i, c in enumerate(reply.get("calls", []))])
            time.sleep(.15)
        raise TimeoutError("Истекло время ожидания ответа этого чата")
    finally:
        prompt.unlink(missing_ok=True)
        answer.unlink(missing_ok=True)


def spec(name, description, field=None):
    fields = {field: {"type": "string"}} if field else {}
    return dict(name=name, description=description, schema=dict(type="object", properties=fields,
                required=list(fields), additionalProperties=False))


def call_mcp(endpoint, feed, name, /, **args):
    return request(endpoint, feed, name, args)


def run(task, workspace, folder, session, config, skills, feed, approve, history=(), market=None, notify=lambda e: None, model=MODEL):
    run_id = str(uuid.uuid4())
    log = event_log(folder / "events.jsonl", session, run_id, notify)
    log("user", {"text": task})
    pinned = dict(skills or {})
    tools, handlers = [], {}
    def add(tool, fn):
        tools.append(tool)
        handlers[tool["name"]] = fn
    def load(name):
        pkg = pinned[name]
        log("skill_loaded", dict(name=name, hash=pkg["hash"]))
        return pkg["text"]
    def install(name):
        if name in config["disabled"]:
            raise ValueError("Скилл отключён в настройках")
        if name in pinned:
            return "Скилл уже установлен."
        pinned[name] = market.install(config["source"], name)
        log("skill_installed", {k:v for k,v in pinned[name].items() if k != "text"})
        return "Установлен. Полные инструкции доступны через load_skill."
    if skills is not None:
        listing = {k:v["description"] for k,v in pinned.items()}
        log("skills_discovered", listing)
        add(spec("load_skill", "Load the complete instructions for a relevant skill.", "name"), load)
        if market and config["check"]:
            add(spec("search_skills", "Find relevant uninstalled skills in the local market. Empty query lists all.", "query"),
                lambda query: json.dumps(market.search(config["source"], query), ensure_ascii=False))
            add(spec("install_skill", "Install one named market skill after user approval.", "name"), install)
    endpoints = read(SERVERS)
    for server in config["servers"]:
        try:
            endpoint = endpoints[server]
            for tool in request(endpoint, feed):
                name = tool["name"]
                full = f"mcp__{server}__{name}"
                add(dict(name=full, description=tool.get("description", ""), schema=tool["inputSchema"]),
                    partial(call_mcp, endpoint, feed, name))
            log("mcp_connected", dict(server=server, tools=[t["name"] for t in tools if t["name"].startswith(f"mcp__{server}__")]))
        except (OSError, ValueError, RuntimeError, KeyError) as error:
            log("mcp_error", dict(server=server, error=str(error)))
    payload = dict(task=task, run_id=run_id, history=history, tools=tools, policy=str(config.get("policy", ROOT / "policy.json")),
                   workspace=str(workspace.resolve()), provider=model, mode=config["mode"], plan=config["plan"])
    if skills is not None:
        payload["catalog"] = "Available skills (name: description): " + json.dumps(listing, ensure_ascii=False) + ". Load relevant instructions before acting; skip unrelated skills."
    proc = subprocess.Popen([str(ROOT / "agent"), "wire"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            text=True, encoding="utf-8", cwd=ROOT)
    def send(value):
        proc.stdin.write(json.dumps(value, ensure_ascii=False) + "\n")
        proc.stdin.flush()
    final = dict(status="FAILED", text="Runtime завершился до ответа")
    try:
        send(payload)
        for line in proc.stdout:
            msg = json.loads(line)
            kind, data = msg["type"], msg["data"]
            if kind == "dispatch":
                try:
                    handler = handlers[data["name"]]
                    arguments = json.loads(data["arguments"])
                    if data["name"].startswith("mcp__"):
                        log("mcp_call", data)
                    value = handler(**arguments)
                    send(dict(ok=True, output=value))
                except (OSError, RuntimeError, ValueError, KeyError, TypeError) as error:
                    send(dict(ok=False, output=str(error)))
            elif kind == "model":
                log("model_wait", dict(directory=str((HOME / "bridge" / run_id).relative_to(HOME))))
                send(bridge(data, run_id))
            elif kind == "approval":
                log(kind, data)
                allow = approve(scrub(data))
                log("decision", dict(allow=allow))
                send(dict(allow=allow))
            elif kind == "finished":
                final = data
            else:
                log(kind, data)
    except (ValueError, OSError, RuntimeError) as error:
        final = dict(status="FAILED", text=str(error))
    finally:
        try:
            proc.stdin.close()
        except BrokenPipeError:
            pass
        proc.stdout.close()
        if proc.poll() is None:
            proc.terminate()
        proc.wait()
    final = scrub(final)
    log("finished", final)
    if final["status"] in ("ANSWERED", "COMPLETED"):
        try:
            save(folder / "report.json", json.loads(final["text"]))
        except ValueError:
            pass
    return final
