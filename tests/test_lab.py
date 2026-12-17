import json
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from lab import app, evals, market, runtime
from lab.analysis import doctor, metrics
from lab.evals import CASES, check, decision
from lab.files import read, save
from lab.verify import verify


class MarketTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name).resolve()
        self.market = market.Market(root / "state")
        self.catalog = root / "market"
        shutil.copytree(market.MARKET, self.catalog)
        target = patch.object(market, "MARKET", self.catalog)
        target.start()
        self.addCleanup(target.stop)
        self.logs = []
        self.settings = dict(source="v2", check=True, auto_update=True)

    def refresh(self, accepted=True, **overrides):
        def evaluate(name, old, new):
            self.assertEqual(name, "net-sales")
            self.assertEqual([old["version"], new["version"]], [1, 2])
            return {"accepted":accepted}
        self.market.refresh({**self.settings, **overrides}, evaluate,
                            lambda kind,data:self.logs.append((kind,data)))

    def test_update_pins_running_version_and_rollback_is_durable(self):
        self.refresh(source="v1")
        self.assertEqual([r["name"] for r in self.market.search("v1", "продаж")], ["net-sales"])
        self.market.install("v1", "net-sales")
        running = self.market.snapshot()
        self.refresh(check=False)
        self.assertEqual(len(self.logs), 1)
        self.refresh(auto_update=False)
        self.assertEqual(self.logs[1][1]["new"], ["by-currency"])
        self.assertEqual(self.market.snapshot()["net-sales"]["version"], 1)
        self.refresh()
        self.refresh()
        self.assertEqual(self.market.snapshot()["net-sales"]["version"], 2)
        self.assertEqual(running["net-sales"]["version"], 1)
        self.assertNotIn("by-currency", self.market.snapshot())
        self.assertEqual(sum(kind == "market_decision" for kind,_ in self.logs), 1)
        self.assertEqual(self.market.rollback("net-sales"), 1)
        self.refresh()
        self.assertEqual(self.market.snapshot()["net-sales"], running["net-sales"])

    def test_rejection_offline_and_corrupt_package_preserve_installed_copy(self):
        old = self.market.install("v1", "net-sales")
        self.refresh(accepted=False)
        self.assertEqual(self.market.snapshot()["net-sales"], old)
        manifest = self.catalog / "v2.json"
        rows = read(manifest)
        next(r for r in rows if r["name"]=="net-sales")["hash"] = "invalid"
        save(manifest, rows)
        self.refresh()
        self.assertEqual(self.logs[-1][0], "market_error")
        manifest.unlink()
        self.refresh()
        self.assertEqual(self.logs[-1][0], "market_error")
        self.assertEqual(self.market.snapshot()["net-sales"], old)

    def test_older_catalog_and_malformed_rows_preserve_installed_copy(self):
        current = self.market.install("v2", "net-sales")
        self.refresh(source="v1")
        self.assertEqual([kind for kind, _ in self.logs], ["market_check"])
        save(self.catalog / "v2.json", [None])
        self.refresh()
        self.assertEqual(self.logs[-1][0], "market_error")
        self.assertEqual(self.market.snapshot()["net-sales"], current)


class JournalTest(unittest.TestCase):
    def test_resume_skips_saved_trials_and_verify_detects_changed_answer(self):
        def fake_run(task, ws, folder, session, *args, **kwargs):
            log = runtime.event_log(folder / "events.jsonl", session, session)
            log("user", {"text":task})
            log("finished", {"status":"ANSWERED","text":"{}"})
            save(folder / "report.json", {})
        with tempfile.TemporaryDirectory() as directory, patch.object(evals, "run", side_effect=fake_run) as run:
            path, rows = evals.evaluate({"A":None, "B":{}}, directory)
            self.assertEqual(verify(path), 30)
            run.reset_mock()
            self.assertEqual(evals.evaluate({"A":None, "B":{}}, directory)[0], path)
            run.assert_not_called()
            journal = path / rows[0]["log"]
            events = runtime.events(journal)
            events[-1]["data"]["text"] = '{"changed":true}'
            journal.write_text("".join(json.dumps(e) + "\n" for e in events))
            with self.assertRaisesRegex(ValueError, "Финальный ответ"):
                verify(path)

    def test_missing_usage_and_real_zero_are_distinct(self):
        one = [{"type":"model_call", "data":{}}, {"type":"usage", "data":{}}]
        measured = [{"type":"model_call", "data":{}}, {"type":"usage", "data":{"input_tokens":42,"output_tokens":0}}]
        self.assertIsNone(metrics(one)["output_tokens"])
        self.assertEqual(metrics(one + measured)["usage"], "partial")
        self.assertEqual(metrics(measured)["output_tokens"], 0)
        self.assertEqual(metrics(measured)["usage"], "complete")

    def test_findings_reference_error_evidence_and_skip_successful_reads(self):
        def row(i, kind, **data):
            return dict(id=str(i), run_id="r", type=kind, data=data)
        failure = dict(name="read_file",result=dict(ok=False,output="missing"))
        problem = [row(1,"skill_loaded",name="stock-alert"),row(2,"tool_result",**failure),
                   row(3,"tool_result",**failure),row(4,"finished",status="ANSWERED")]
        findings = doctor(problem)["findings"]
        self.assertEqual({tuple(f["events"]) for f in findings}, {("2","3"),("1","4")})
        ok = [row(1,"skill_loaded",name="stock-alert"),row(2,"tool_call",name="read_file"),
              row(3,"tool_result",name="read_file",result=dict(ok=True,output="[]")),row(4,"finished")]
        self.assertEqual(doctor(ok)["findings"], [])

    def test_outcome_is_checked_independently_of_skill_routing(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            case = next(c for c in CASES if c["id"]=="sales")
            save(path/"report.json", case["expected"])
            result = check(case, path, [], True)
            self.assertTrue(result["outcome_pass"])
            self.assertFalse(result["routing_pass_or_na"])
            save(path/"report.json", {"RUB":"15360","EUR":3700})
            self.assertFalse(check(case, path, [], False)["outcome_pass"])


class RuntimeTest(unittest.TestCase):
    def test_secrets_are_hidden_in_title_journal_and_report(self):
        secret = "Bearer " + "x" * 70
        reply = dict(role="assistant", content=json.dumps({"value":secret}), calls=[])
        with tempfile.TemporaryDirectory() as tmp, patch.object(app, "HOME", Path(tmp)), \
                patch.object(app, "Market", return_value=market.Market(Path(tmp))), \
                patch.object(app, "settings", return_value={**runtime.DEFAULT, "servers":[]}), \
                patch.object(runtime, "bridge", return_value=reply), \
                patch.object(app, "run", side_effect=lambda *args:runtime.run(*args, model="bridge")):
            key = app.new_session()
            final = app.chat(key, secret, lambda _:False)
            self.assertEqual(json.loads(final["text"]), {"value":"[скрыто]"})
            folder = app.session_dir(key)
            self.assertEqual(read(folder / "session.json")["title"], "[скрыто]")
            self.assertEqual(read(next(folder.glob("runs/*/report.json"))), {"value":"[скрыто]"})
            self.assertNotIn("x"*12, json.dumps(app.journal(key)))

    def test_install_cannot_reactivate_disabled_skill(self):
        config = {**runtime.DEFAULT, "servers":[], "disabled":["net-sales"]}
        calls = [dict(id="1",name="install_skill",arguments='{"name":"net-sales"}')]
        responses = [dict(role="assistant",content="",calls=calls),dict(role="assistant",content="Готово",calls=[])]
        with tempfile.TemporaryDirectory() as tmp, patch.object(runtime,"bridge",side_effect=responses):
            folder = Path(tmp).resolve()
            store = market.Market(folder)
            store.install("v1","net-sales")
            ws = folder / "workspace"
            ws.mkdir()
            runtime.run("Установи net-sales",ws,folder,"test",config,{},None,lambda _:True,market=store,model="bridge")
            rows = runtime.events(folder / "events.jsonl")
            self.assertNotIn("skill_installed", [e["type"] for e in rows])
            self.assertIn("Скилл отключён в настройках", metrics(rows)["errors"])

    def test_mcp_can_accept_name_as_an_argument(self):
        with patch.object(runtime, "request") as request:
            runtime.call_mcp({}, [], "lookup", name="item")
            request.assert_called_once_with({}, [], "lookup", {"name":"item"})

    def test_mcp_calls_and_policy_rejections_return_to_model_and_journal(self):
        interactions = iter([("mcp__ledger__audit", {}),("mcp__ledger__payments", {}),None])
        prompts = []
        def reply(frame, run_id):
            prompts.append(frame)
            action = next(interactions)
            calls = ([dict(name=action[0], arguments=json.dumps(action[1]), id=str(len(prompts)))] if action else [])
            return dict(role="assistant", content="" if action else "Источник недоступен.", calls=calls)
        with tempfile.TemporaryDirectory() as directory, patch.object(runtime, "bridge", reply):
            folder = Path(directory).resolve()
            ws = folder/"workspace"
            ws.mkdir()
            final = runtime.run("Прочитай реестр", ws, folder, "test", runtime.DEFAULT,
                                None, None, lambda _:self.fail("unexpected approval"), model="bridge")
            self.assertEqual(final["status"], "ANSWERED")
            rows = runtime.events(folder/"events.jsonl")
            results = [r["data"]["result"] for r in rows if r["type"]=="tool_result"]
        self.assertEqual(metrics(rows)["mcp_calls"], {"mcp__ledger__payments":1})
        self.assertEqual(len(doctor(rows)["findings"]), 1)
        self.assertNotIn("mcp__ledger__audit", [t["name"] for t in prompts[0]["tools"]])
        self.assertNotIn("load_skill", [t["name"] for t in prompts[0]["tools"]])
        self.assertIn("Unknown tool", results[0]["output"])
        self.assertFalse(results[1]["ok"])
        self.assertIn("SOURCE_UNAVAILABLE", prompts[-1]["messages"][-2]["content"])

    def test_update_gate_checks_quality_usage_and_cost_before_acceptance(self):
        rows = [dict(case_id=c["id"], version=v, trial=n, outcome_pass=True, routing_pass_or_na=True,
                     tools_pass=True, policy_pass=True, usage="complete", requests=1, tools={}, skill_activations={},
                     mcp_calls={}, errors=[], status="ANSWERED", input_tokens=80, output_tokens=20)
                for c in CASES for v in ("old","new") for n in range(1,4)]
        self.assertTrue(decision(rows)[0])
        self.assertFalse(decision(rows[:-1])[0])
        for change in (dict(outcome_pass=False), dict(usage="partial"), dict(input_tokens=2500), dict(policy_pass=False)):
            with self.subTest(change=change):
                self.assertFalse(decision([*rows[:-1], {**rows[-1], **change}])[0])
