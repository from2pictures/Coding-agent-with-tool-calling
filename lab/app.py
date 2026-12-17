import time
import uuid
import shutil
from .analysis import doctor
from .evals import baseline, compare, prepare
from .files import HOME, ROOT, locked, read, save
from .market import MARKET, Market, catalog
from .runtime import DATA, SERVERS, event_log, events, request, run, scrub, settings


def session_dir(key):
    if not key or uuid.UUID(key).hex != key:
        raise ValueError("Некорректный номер сессии")
    return HOME / "sessions" / key


def sessions():
    paths = (ROOT / "evidence/sessions", HOME / "sessions")
    by_id = {p.parent.name:p for base in paths for p in base.glob("*/session.json")}
    return sorted(by_id.values(), key=lambda p:p.stat().st_mtime, reverse=True)


def new_session():
    key = uuid.uuid4().hex
    folder = session_dir(key)
    prepare(folder / "workspace", "")
    save(folder / "session.json", {"id":key,"title":"Новый диалог"})
    return key


def journal(key):
    folder = session_dir(key)
    if not (folder / "session.json").exists():
        folder = ROOT / "evidence/sessions" / key
    return [e for path in sorted(folder.glob("runs/*/events.jsonl")) for e in events(path)]


def chat(key, task, approve, notify=lambda e:None):
    if not task.strip() or len(task)>24000:
        raise ValueError("Введите сообщение длиной до 24 000 символов")
    folder = session_dir(key)
    with locked(folder / ".lock"):
        if not (folder / "session.json").exists():
            shutil.copytree(ROOT / "evidence/sessions" / key, folder, dirs_exist_ok=True)
        history = []
        for e in journal(key):
            if e["type"] in ("user","finished"):
                history.append(dict(role="user" if e["type"]=="user" else "assistant", content=e["data"]["text"]))
        market = Market()
        config = settings()
        record = read(folder / "session.json")
        if not history:
            record["title"] = scrub(task)[:64]
        save(folder / "session.json", record)
        log = maintenance_log()
        skills = market.snapshot(config["disabled"], lambda reason: log("skill_error",dict(error=reason)))
        return run(task, folder/"workspace", folder/"runs"/str(time.time_ns()), key, config, skills,
                   read(DATA/"payments.json"), approve, history, market, notify)


def maintenance_log():
    return event_log(HOME/"market-events.jsonl","market",uuid.uuid4().hex)


def refresh():
    Market().refresh(settings(), compare, maintenance_log())


def configure(values):
    cfg = {**settings(), **values}
    if cfg["source"] not in [p.stem for p in MARKET.glob("*.json")] or cfg["mode"] not in ("SAFE","AUTO"):
        raise ValueError("Неизвестный источник или режим")
    if not set(cfg["servers"]) <= set(read(SERVERS)) or not all(type(cfg[k]) is bool for k in ("check","auto_update","plan")):
        raise ValueError("Некорректные настройки")
    save(HOME/"settings.json", {k:cfg[k] for k in settings()})
    refresh()


def inventory():
    cfg, m = settings(), Market()
    try:
        entries = catalog(cfg["source"]) if cfg["check"] else {}
    except (ValueError, KeyError, OSError):
        entries = {}
    return dict(settings=cfg, sources=[p.stem for p in sorted(MARKET.glob("*.json"))],
                skills=[{k:v for k,v in s.items() if k!="text"} for s in m.snapshot().values()],
                catalog=entries, servers=list(read(SERVERS)),
                decisions=m.state()["decisions"], previous=list(m.state()["previous"]),
                events=events(HOME/"market-events.jsonl")[-30:])


def mcp_tools():
    return {k:request(read(SERVERS)[k], read(DATA/"payments.json")) for k in settings()["servers"]}


def rollback(name):
    version = Market().rollback(name)
    maintenance_log()("rollback", dict(name=name, version=version))
    return version


def reports():
    return sorted([*list((HOME/"evals").glob("*/summary.json")), *list((ROOT/"evidence").glob("*/summary.json"))],
                  key=lambda p:p.stat().st_mtime, reverse=True)
