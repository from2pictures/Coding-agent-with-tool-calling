import re
from .files import HOME, ROOT, digest, locked, read, save

MARKET = ROOT / "market"
SKU = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")


def package(text, name):
    header = re.fullmatch(r"---\r?\n(.+?)\r?\n---\r?\n(.+)", text, re.S)
    if not header or not header[2].strip() or len(text.encode()) > 32768:
        raise ValueError(f"Некорректный SKILL.md в {name}")
    meta = dict(re.findall(r"^([a-z]+):[ \t]*(.*(?:\n[ \t]+[^\n]*)*)", header[1], re.M))
    description = " ".join(meta.get("description", "").lstrip(">|- ").split())
    if not SKU.fullmatch(name) or meta.get("name") != name or not description:
        raise ValueError(f"Проверьте name и description в {name}/SKILL.md")
    return dict(name=name, description=description, text=text, hash=digest(text))


def catalog(source):
    manifest = MARKET / f"{source}.json"
    if manifest.parent.resolve() != MARKET or not SKU.fullmatch(source):
        raise ValueError("Неизвестный источник")
    rows = read(manifest)
    if not isinstance(rows, list):
        raise ValueError("Каталог недоступен")
    entries = {}
    for row in rows:
        if (not isinstance(row, dict) or
                not all(isinstance(row.get(k), str) and row[k].strip() for k in ("name", "description", "path", "hash")) or
                not SKU.fullmatch(row["name"]) or row["name"] in entries or
                type(row.get("version")) is not int or row["version"] < 1):
            raise ValueError("Некорректная запись каталога")
        entries[row["name"]] = row
    return entries


def fetch(source, name):
    row = catalog(source)[name]
    path = (MARKET / row["path"]).resolve()
    path.relative_to(MARKET)
    pkg = package(path.read_text(), name)
    if row["hash"] != pkg["hash"]:
        raise ValueError(f"Хеш пакета {name} не совпал")
    return dict(pkg, source="local", revision=source, version=row["version"])


class Market:
    def __init__(self, home=HOME):
        self.home = home
        self.file = home / "market.json"

    def state(self):
        return read(self.file, dict(installed={}, seen=[], decisions={}, previous={}))

    def snapshot(self, disabled=(), warn=print):
        skills = {}
        for path in sorted((ROOT / "skills").glob("*/SKILL.md")):
            try:
                skills[path.parent.name] = package(path.read_text(), path.parent.name)
            except (OSError, ValueError) as error:
                warn(str(error))
        skills.update(self.state()["installed"])
        return {k: v for k, v in skills.items() if k not in disabled}

    def change(self, operation):
        with locked(self.home / "market.lock"):
            state = self.state()
            result = operation(state)
            save(self.file, state)
            return result

    def search(self, source, query=""):
        names = self.snapshot()
        return [r for n, r in catalog(source).items() if n not in names and
                any(w in (n + " " + r["description"]).lower() for w in query.lower().split() or [""])]

    def install(self, source, name):
        pkg = fetch(source, name)
        def add(state):
            current = state["installed"].setdefault(name, pkg)
            if current["hash"] != pkg["hash"]:
                raise ValueError("Обновление требует сравнения версий")
            return current
        return self.change(add)

    def refresh(self, settings, evaluate, log):
        if not settings["check"]:
            return
        source = settings["source"]
        try:
            rows = catalog(source)
            def discover(state):
                new = sorted(set(rows) - set(state["seen"]))
                state["seen"] = sorted(set(rows) | set(state["seen"]))
                return new
            log("market_check", dict(source=source, new=self.change(discover)))
            for name, old in self.state()["installed"].items():
                if name not in rows or rows[name]["version"] <= old["version"] or rows[name]["hash"] == old["hash"]:
                    continue
                key = old["hash"] + "-" + rows[name]["hash"]
                log("candidate", dict(name=name, old=old["hash"], new=rows[name]["hash"]))
                if not settings["auto_update"] or key in self.state()["decisions"]:
                    continue
                new = fetch(source, name)
                report = evaluate(name, old, new)
                def decide(state):
                    if state["installed"][name]["hash"] != old["hash"] or key in state["decisions"]:
                        return "superseded"
                    state["decisions"][key] = report
                    if report["accepted"]:
                        state["previous"][name] = old
                        state["installed"][name] = new
                    return "accepted" if report["accepted"] else "rejected"
                log("market_decision", dict(name=name, old=old["hash"], new=new["hash"], decision=self.change(decide), **report))
        except (OSError, ValueError, KeyError, RuntimeError) as error:
            log("market_error", dict(error=str(error)))

    def rollback(self, name):
        def undo(state):
            old = state["previous"].pop(name)
            state["installed"][name] = old
            return old["version"]
        return self.change(undo)
