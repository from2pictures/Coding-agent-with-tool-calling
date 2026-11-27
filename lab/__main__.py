import argparse
import json
import sys
from pathlib import Path
from .app import chat, compare, journal, maintenance_log, new_session, refresh, rollback
from .analysis import doctor
from .evals import baseline
from .files import HOME, save
from .market import Market
from .runtime import settings


def cli():
    parser = argparse.ArgumentParser(prog="./agent")
    parser.add_argument("command", choices=("chat","ui","eval","verify","doctor","compare","inbox","reply"))
    parser.add_argument("id", nargs="?")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--out", type=Path, default=HOME/"evals")
    parser.add_argument("--workers", type=int, default=3)
    args = parser.parse_args()
    if args.command == "verify":
        from .verify import verify
        folders = sorted(args.out.glob("*/manifest.json"))
        if not folders:
            parser.error("По указанному пути нет сохранённых экспериментов")
        for p in folders:
            print(f"{p.parent.name} — проверено попыток: {verify(p.parent)}")
        return
    if not 1 <= args.workers <= 30:
        parser.error("Число параллельных запусков должно быть от 1 до 30")
    if args.command == "ui":
        from .web import serve
        return serve(args.port)
    if args.command == "inbox":
        for p in sorted((HOME/"bridge").glob("*/*.request.json")):
            print(p if not args.id else p.read_text() if p.stem.split(".")[0]==args.id else "", end="\n")
        return
    if args.command == "reply":
        paths = list((HOME/"bridge").glob("*/*.request.json"))
        p = next(p for p in paths if p.name.split(".")[0]==args.id)
        return save(p.with_name(args.id+".answer.json"), json.load(sys.stdin))
    if args.command == "eval":
        out, _ = baseline(args.out.resolve(), workers=args.workers)
        print(out/"report.md")
        return
    if args.command == "compare":
        from .market import fetch
        market = Market()
        if "net-sales" not in market.state()["installed"]:
            market.install("v1","net-sales")
        old, candidate = (fetch(source, "net-sales") for source in ("v1","v2"))
        report = compare("net-sales", old, candidate, args.out.resolve(), workers=args.workers)
        config = {**settings(),"source":"v2","check":True,"auto_update":True}
        def checked(name, installed, new):
            if name == "net-sales" and installed["hash"] == old["hash"] and new["hash"] == candidate["hash"]:
                return report
            return compare(name, installed, new, args.out.resolve(), workers=args.workers)
        market.refresh(config, checked, maintenance_log())
        print(json.dumps(report,ensure_ascii=False,indent=2))
        return
    if args.command == "doctor":
        from .runtime import events
        if not args.id:
            parser.error("Укажите ID сессии или путь к events.jsonl")
        path = Path(args.id)
        rows = events(path) if path.is_file() else journal(args.id)
        print(json.dumps(doctor(rows),ensure_ascii=False,indent=2))
        return
    refresh()
    key = args.id or new_session()
    print(f"Сессия {key} · /stats /doctor /rollback ИМЯ /exit", flush=True)
    for line in sys.stdin:
        task = line.strip()
        if not task: continue
        if task == "/exit": break
        if task in ("/stats","/doctor"):
            report = doctor(journal(key))
            print(json.dumps(report if task=="/doctor" else report["session"],ensure_ascii=False,indent=2))
        elif task.startswith("/rollback "):
            print(rollback(task.split()[1]))
        else:
            result = chat(key, task, lambda data:input(f"{json.dumps(data,ensure_ascii=False)}\nРазрешить? [y/N] ").lower() in ("y","да"),
                          lambda e:print(e["type"], json.dumps(e["data"],ensure_ascii=False)[:240], flush=True))
            print(result["text"],flush=True)


if __name__ == "__main__":
    cli()
