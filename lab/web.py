import json
import secrets
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
from . import app
from .analysis import doctor
from .files import HOME, ROOT, read
from .market import Market
from .runtime import scrub

def serve(port):
    token = secrets.token_urlsafe()
    mutex = threading.Lock()
    job = dict(busy=False, error="", pending=None)
    answers = {}
    def start(fn):
        with mutex:
            if job["busy"]:
                raise ValueError("Дождитесь окончания текущей операции")
            job.update(busy=True, error="")
        def work():
            try:
                fn()
            except Exception as error:
                job["error"] = scrub(str(error))
            finally:
                job.update(busy=False, pending=None)
        threading.Thread(target=work,daemon=True).start()
    def approve(session, data):
        key = secrets.token_hex(12)
        signal = threading.Event()
        answers[key] = [signal,False]
        job["pending"] = dict(id=key, session=session, action=data)
        try:
            signal.wait(300)
            return answers[key][1]
        finally:
            job["pending"] = None
            answers.pop(key,None)
    class Web(BaseHTTPRequestHandler):
        def log_message(self,*args):
            pass

        def output(self, data, mime="application/json", status=200):
            body = (json.dumps(data, ensure_ascii=False) if mime=="application/json" else data).encode()
            self.send_response(status)
            self.send_header("Content-Type",mime+"; charset=utf-8")
            self.send_header("Cache-Control","no-store")
            self.send_header("X-Content-Type-Options","nosniff")
            self.send_header("Content-Length",str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.headers.get("Host") != f"127.0.0.1:{self.server.server_port}":
                return self.output("Invalid Host",status=403)
            url = urlparse(self.path)
            args = {k:v[0] for k,v in parse_qs(url.query).items()}
            try:
                if url.path=="/":
                    return self.output((ROOT/"lab/index.html").read_text().replace("$TOKEN",token),"text/html")
                if url.path=="/state":
                    return self.output(dict(**job,sessions=[read(p) for p in app.sessions()], **app.inventory(),
                                       reports=[p.parent.name for p in app.reports()]))
                if url.path=="/session":
                    rows = app.journal(args["id"])
                    return self.output(dict(events=rows,doctor=doctor(rows)))
                if url.path=="/tools":
                    return self.output(app.mcp_tools())
                if url.path=="/report":
                    folder = next(p.parent for p in app.reports() if p.parent.name==args["id"])
                    file = args.get("file","summary.json")
                    path = (folder/file).resolve()
                    path.relative_to(folder.resolve())
                    if path.name not in ("summary.json","trials.json","events.jsonl","decision.json","report.md"):
                        raise ValueError("Неизвестный файл отчёта")
                    return self.output(path.read_text(),"text/plain")
                self.output("Неизвестный маршрут",status=404)
            except (ValueError, OSError, KeyError, StopIteration) as error:
                self.output(str(error),status=400)

        def do_POST(self):
            if self.path!="/action" or self.headers.get("X-Lab") != token or self.headers.get("Host")!=f"127.0.0.1:{self.server.server_port}":
                return self.output("Неверный адрес или токен",status=403)
            try:
                size = int(self.headers.get("Content-Length",0))
                if not 0<size<=131072: raise ValueError("Размер запроса вне лимита")
                d = json.loads(self.rfile.read(size))
                op = d["action"]
                if op=="new":
                    return self.output(app.new_session())
                if op=="approve":
                    slot = answers[d["id"]]
                    slot[1] = d["allow"] is True
                    slot[0].set()
                elif op=="chat": start(lambda:app.chat(d["id"],d["text"],lambda data:approve(d["id"],data)))
                elif op=="settings": start(lambda:app.configure(d["settings"]))
                elif op=="refresh": start(app.refresh)
                elif op=="rollback": start(lambda:app.rollback(d["name"]))
                elif op=="install":
                    def install():
                        pkg = Market().install(app.settings()["source"],d["name"])
                        app.maintenance_log()("skill_installed",{k:v for k,v in pkg.items() if k!="text"})
                    start(install)
                elif op=="eval": start(app.baseline)
                else: raise ValueError("Неизвестное действие")
                self.output(True)
            except (ValueError, OSError, KeyError) as error:
                self.output(str(error),status=400)
    server = ThreadingHTTPServer(("127.0.0.1",port),Web)
    print(f"http://127.0.0.1:{server.server_port}",flush=True)
    start(app.refresh)
    server.serve_forever()
