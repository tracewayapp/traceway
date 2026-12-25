"""Both CLIs against a server that plays one scene: a token another process renewed, setup plans whose
answers a real server rarely gives, and Traceway Cloud's AI SRE routes."""
import json
import os
import subprocess
import tempfile
import threading
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import cli_contract as contract
from mcp import Stdio, init


HASH = "1b74e1356d9e56ab"
STATUS = dict(organizationId=7, on=True, state="on", freeFixesLeft=2, monthSpentCents=140, monthlyMaxCents=5000,
              monthResets="2027-01-01T00:00:00Z", bugFixCents=100, slackAnswerCents=10, slackChannel="#errors",
              projects=[dict(projectId="p1", name="Checkout", repository="acme/checkout", pullRequests=True),
                        dict(projectId="p2", name="Web", repository="acme/web", pullRequests=False),
                        dict(projectId="p3", name="Döner", unknown=1)],
              working=[dict(issue=HASH, subject="ZeroDivisionError", projectName="Checkout",
                            step="Testing the fix", started="2026-12-02T10:05:00+02:00")],
              pageUrl="https://cloud.example/ai-sre?organizationId=7", extra="dropped")
RUNS = [dict(status="queued"), dict(status="running", step="Testing The Fix"), dict(status="failed", subject="Boom"),
        dict(status="canceled"), dict(status="completed", outcome="pull_request", title="Fix <it>", subject="Boom"),
        dict(status="completed", outcome="issue"), dict(status="completed")]
ANSWERS = {"GET /status": (200, STATUS), "GET /runs": (200, dict(total=9, page=1, pageSize=20, runs=[
               dict(dict(id=str(i), project="p1", projectName="Checkout", issue=HASH, source="auto", phase="x", outcome="", title="",
                         subject="", url="https://github.example/1", created="2026-12-02T10:05:00Z", completed=None), **r)
               for i, r in enumerate(RUNS)])),
           "POST /switch": (200, dict(on=True, message="On for its free bug fixes", url="https://cloud.example/ai-sre")),
           "POST /projects/p1/investigate": (202, dict(id="run-1")), "PUT ": (200, dict(ok=True, monthlyMaxCents=1230))}
COMMANDS = [["status"], ["reports"], ["reports", "--page", "2", "--page-size", "100"], ["investigate", "--yes", " 1B74E1356D9E56AB "],
            ["enable", "--yes"], ["disable", "--yes"], ["limit", "--yes", "$12.39"], ["limit", "--yes", "0.29"],
            ["limit", "--yes", "1e3"], ["enable"], ["investigate", HASH], ["limit", "5"]]


def read(path):
    with open(path) as f:
        return f.read()


class Stub(unittest.TestCase):
    maxDiff = None

    def serve(self, answer):
        """Answers with what `answer(method, path, token, body)` returns: (status, JSON)."""
        class Handler(BaseHTTPRequestHandler):
            def reply(self):
                if self.path == "/" and self.headers["Accept"] == "text/html":
                    return self.send_error(404)  # A program on the developer's machine looking for web pages.
                body = self.rfile.read(int(self.headers["Content-Length"] or 0))
                status, data = answer(self.command, self.path, (self.headers["Authorization"] or "").removeprefix("Bearer "),
                                      json.loads(body) if body else None)
                data = json.dumps(data).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_POST = do_PUT = reply

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return f"http://127.0.0.1:{server.server_port}"

    def both(self, scene, keys=("GO_CLI", "CLI"), compare=contract.differences):
        """Plays the scene with each CLI in a folder of its own and expects the same of them."""
        seen = []
        for key in keys:
            with tempfile.TemporaryDirectory() as home:
                seen.append(scene(os.environ[key], home))
        self.assertEqual(compare(*seen), [])
        return seen[1]

    def write(self, home, base, name, data, app="traceway"):
        path = os.path.join(home, base, app, name + ".json")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            json.dump(data, f)

    def login(self, home, jwt, refresh):
        self.write(home, ".local/state", "state", dict(current_profile="default", profiles=dict(default=dict(
            jwt=jwt, refresh_token=refresh, token_expires_at=1, credential_kind="device", current_project_id="p1"))))

    def saved(self, home):
        profile = json.loads(read(os.path.join(home, ".local/state/traceway/state.json")))["profiles"]["default"]
        return profile["jwt"], profile["refresh_token"], profile["current_project_id"]

    def refresh(self, spend):
        """`spend(home, token, valid)` answers POST auth/token; `valid` holds the access tokens accepted."""
        def scene(cli, home):
            calls, valid = [], set()

            def answer(method, path, token, body):
                calls.append((path.split("?")[0], token, (body or {}).get("refresh_token")))
                if path == "/api/auth/token":
                    return spend(home, body["refresh_token"], valid)
                return (200, []) if token in valid else (401, dict(error="unauthorized"))
            url = self.serve(answer)
            self.write(home, ".config", "config", dict(profiles=dict(default=dict(url=url, username="a@example.com"))))
            self.login(home, "old", "one")
            return self.play(cli, home, calls, valid)
        return self.both(scene)

    def run_cli(self, cli, home, *args, stdin="", **env):
        p = subprocess.run([cli, *args], input=stdin, env=dict(PATH=os.environ["PATH"], HOME=home, **env), capture_output=True,
                           text=True, timeout=20)
        return p.returncode, p.stdout, p.stderr

    def mcp(self, cli, home, **env):
        rpc = Stdio.__new__(Stdio)
        rpc.home, rpc.seq = tempfile.TemporaryDirectory(), 0
        rpc.process = subprocess.Popen([cli, "mcp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                       env=dict(PATH=os.environ["PATH"], HOME=home, **env))
        rpc.hello = rpc.call("initialize", **init())
        rpc.call("notifications/initialized")
        return rpc

    def test_refresh_race(self):
        """Another process spends the refresh token first and saves the new ones a moment later."""
        def spend(home, token, valid):
            self.login(home, "new", "two")
            valid.add("new")
            return 400, dict(error="invalid_grant")

        def play(cli, home, calls, valid):
            code, out, err = self.run_cli(cli, home, "projects", "list")
            self.assertEqual((code, err), (0, ""))
            return calls, self.saved(home)
        self.play = play
        calls, saved = self.refresh(spend)
        self.assertEqual(calls, [("/api/projects", "old", None), ("/api/auth/token", "", "one"), ("/api/projects", "new", None)])
        self.assertEqual(saved, ("new", "two", "p1"))

    def test_refresh_refused(self):
        def play(cli, home, calls, valid):
            code, out, err = self.run_cli(cli, home, "projects", "list")
            self.assertEqual((code, json.loads(err)["error"]), (4, "token_expired"))
            return calls, self.saved(home)
        self.play = play
        calls, saved = self.refresh(lambda *_: (400, dict(error="invalid_grant")))
        self.assertEqual((len(calls), saved), (2, ("old", "one", "p1")))

    def test_renewed_elsewhere(self):
        """A long-running MCP server takes over tokens and never presents a spent refresh token."""
        def spend(home, token, valid):
            valid.add("third")
            return 200, dict(access_token="third", refresh_token="three", expires_in=900)

        def play(cli, home, calls, valid):
            rpc = self.mcp(cli, home)
            try:
                projects = lambda: self.assertNotIn("isError", rpc.call("tools/call", name="list_projects", arguments={}))
                self.login(home, "new", "two")
                valid.add("new")
                projects()
                valid.clear()
                projects()
            finally:
                rpc.close()
            return calls, self.saved(home)
        self.play = play
        calls, saved = self.refresh(spend)
        self.assertEqual([c for c in calls if c[0] == "/api/auth/token"], [("/api/auth/token", "", "two")])
        self.assertEqual(saved, ("third", "three", "p1"))

    def setup_plan(self, plan, decision, session=None, wait="5s", prepare=lambda home: None):
        def scene(cli, home):
            def answer(method, path, token, body):
                if session:
                    return session
                if path == "/api/setup/session":
                    return 200, dict(organizationId=7, organizationName='Acme "one"', email="a@example.com", backendUrl="")
                return 200, {} if method == "PUT" else decision
            url = self.serve(answer)
            prepare(home)
            with open(os.path.join(home, "plan.json"), "w") as f:
                json.dump(dict(url=url, projects=plan), f)
            code, out, err = self.run_cli(cli, home, "setup", "apply", "--plan", os.path.join(home, "plan.json"),
                                          "--token-stdin", "--wait-timeout", wait, stdin="tws_x\n")
            files = {name: read(os.path.join(home, name)) for name in (".env", "web.env")
                     if os.path.isfile(os.path.join(home, name))}
            clean = lambda s: s.replace(url, "URL").replace(home, "HOME")
            data = json.loads(clean(out)) if out else None
            for row in (data or {}).get("projects", []):
                for key in ("envResult", "uploadTokenResult"):
                    if row.get(key, "").startswith("error: "):
                        row[key] = "error"
            return code, data, clean(err), {k: clean(v) for k, v in files.items()}

        def compare(go, rust):
            errors = contract.error(go[2]), contract.error(rust[2])
            return contract.differences([go[0], go[1], go[3], *errors[0]], [rust[0], rust[1], rust[3], *errors[1]])
        return self.both(scene, compare=compare)

    API = dict(name="API", framework="opentelemetry", envFile=".env", envVar="TRACEWAY_TOKEN")
    WEB = dict(name="Web", framework="react", envFile="web.env", envVar="VITE_TRACEWAY_TOKEN")

    def approved(self, *names):
        return dict(status="approved", projects=[dict(id=n.lower(), name=n, framework="react", token="tok-" + n, sourceMapToken="",
                                                      status="created", backendUrl="") for n in names])

    def test_setup_missing_project(self):
        """A project that is gone is reported; the credentials of the others are written all the same."""
        code, data, err, files = self.setup_plan([self.API, self.WEB], self.approved("Web"))
        self.assertEqual(code, 1)
        self.assertEqual([(p["name"], p["status"]) for p in data["projects"]], [("API", "missing"), ("Web", "created")])
        self.assertIn('"setup_project_missing"', err)
        self.assertEqual(list(files), ["web.env"])
        self.assertIn("VITE_TRACEWAY_TOKEN=tok-Web", files["web.env"])

    def test_setup_unwritable_file(self):
        block = lambda home: open(os.path.join(home, "blocked"), "w").close()
        code, data, err, files = self.setup_plan([dict(self.API, envFile="blocked/.env"), self.WEB], self.approved("API", "Web"),
                                                 prepare=block)
        self.assertEqual((code, [p["envResult"] for p in data["projects"]]), (1, ["error", "created"]))
        self.assertNotIn('"error"', err)
        self.assertIn("tok-Web", files["web.env"])

    def test_setup_answers(self):
        self.assertEqual(self.setup_plan([self.API], self.approved("API"))[0], 0)
        for reason in ("", "Not now"):
            code, _, err, _ = self.setup_plan([self.API], dict(status="rejected", reason=reason))
            self.assertEqual((code, "setup_plan_rejected" in err), (1, True))
        self.assertIn("setup_approval_timeout", self.setup_plan([self.API], dict(status="pending"), wait="1ms")[2])
        self.assertIn("invalid_setup_token", self.setup_plan([self.API], {}, session=(401, dict(error="no")))[2])

    def sre(self, answers, play, keys=("GO_WRITE", "WRITE_CLI"), cloud=True, project="p1"):
        """`answers` maps "METHOD path" below /api/organizations/7/sre to (status, JSON)."""
        def scene(cli, home):
            calls = []

            def answer(method, path, token, body):
                if body and "requestID" in body:
                    self.assertEqual(str(uuid.UUID(body["requestID"], version=4)), body.pop("requestID"))
                calls.append((method, path, token, body))
                if path == "/api/projects":
                    return 200, [dict(id="p0", name="Other", organizationId=1), dict(id="p1", name="Checkout", organizationId=7)]
                return answers.get(f"{method} {path.removeprefix('/api/organizations/7/sre').split('?')[0]}", (404, dict(error="no route")))
            url = self.serve(answer)
            for app in ("traceway", "traceway-write"):
                self.write(home, ".config", "config", dict(profiles=dict(default=dict(url=url, username="a@example.com"))), app)
                self.write(home, ".local/state", "state", dict(current_profile="default", profiles=dict(default=dict(
                    jwt="tok", current_project_id=project))), app)
            env = dict(TRACEWAY_CLOUD_ORIGIN=url) if cloud else {}
            text = json.dumps(play(cli, home, env))
            return json.loads(text.replace(url, "URL")), list(calls)
        return self.both(scene, keys, self.sre_differences)

    def sre_differences(self, go, rust):
        found = contract.differences(go[1], rust[1], "requests")
        self.assertEqual(len(go[0]), len(rust[0]))
        for a, b in zip(go[0], rust[0]):
            if isinstance(a, dict) and "error" in a:
                found += contract.differences(a["error"]["code"], b["error"]["code"])
            elif isinstance(a, dict) and "content" in a:
                found += contract.tool(a, b)
            elif isinstance(a, dict) and "run" in a:
                found += contract.run(a["run"], b["run"], a["args"])
            else:
                found += contract.differences(a, b)
        return found

    def command(self, cli, home, env, *args):
        return dict(args=args, run=self.run_cli(cli, home, "sre", *args, **env))

    def test_sre_commands(self):
        def play(cli, home, env):
            return [self.command(cli, home, env, *args, "--output", mode) for mode in ("json", "table", "yaml") for args in COMMANDS]
        out, calls = self.sre(ANSWERS, play)
        self.assertEqual([o["run"][0] for o in out[:12]], [0] * 9 + [2] * 3)
        self.assertIn("$1.40 of $50.00, resets Jan 1", out[12]["run"][1])
        self.assertIn("Checkout → acme/checkout (pull requests)", out[12]["run"][1])
        writes = [(m, p, b) for m, p, _, b in calls if b is not None][:6]
        self.assertEqual(writes, [
            ("POST", "/api/organizations/7/sre/projects/p1/investigate?projectId=p1", dict(issue=HASH)),
            ("POST", "/api/organizations/7/sre/switch?projectId=p1", dict(enabled=True)),
            ("POST", "/api/organizations/7/sre/switch?projectId=p1", dict(enabled=False)),
            ("PUT", "/api/organizations/7/sre?projectId=p1", dict(monthlyMaxCents=1239)),
            ("PUT", "/api/organizations/7/sre?projectId=p1", dict(monthlyMaxCents=29)),
            ("PUT", "/api/organizations/7/sre?projectId=p1", dict(monthlyMaxCents=100000))])
        empty = {"GET /status": (200, dict(state="off", freeOnly=True)), "GET /runs": (200, {}), "POST /switch": (200, {}),
                 "POST /projects/p1/investigate": (422, dict(error="Connect a repository for this project first")),
                 "PUT ": (403, dict(error="Agent access is off"))}
        self.sre(empty, play)
        self.sre({}, play)

    def test_sre_refused(self):
        """Wrong arguments and another instance are refused before any request."""
        def play(cli, home, env):
            return [self.command(cli, home, env, *args, "--output", "json") for args in [
                ["reports", "--page", "0"], ["reports", "--page-size", "101"], ["reports", "--page=-1"], ["investigate", "--yes", "xyz"],
                ["investigate", "--yes", "1b74e1356d9e56aß"], ["investigate"], *(["limit", "--yes", n] for n in (
                    "abc", "NaN", "Inf", "$", "$$5", "100000.01", "", "1__0", "_1", "1_", " 5"))]]
        out, calls = self.sre(ANSWERS, play)
        self.assertEqual(({o["run"][0] for o in out}, calls), ({2}, []))
        other = lambda cli, home, env: [self.command(cli, home, env, *args, "--output", mode)
                                        for mode in ("json", "table") for args in COMMANDS[:7]]
        out, calls = self.sre(ANSWERS, other, cloud=False)
        self.assertEqual(({o["run"][0] for o in out}, calls), ({2}, []))
        self.assertIn("not_available", out[0]["run"][2])
        self.sre(ANSWERS, other, project="gone")
        self.sre(ANSWERS, other, project="")
        # The read edition has no such command.
        out, _ = self.sre({}, lambda cli, home, env: [self.command(cli, home, env, *args) for args in ([], ["status"], ["--help"])],
                          ("GO_CLI", "CLI"))
        self.assertEqual([[*o["run"][:2], contract.error(o["run"][2])] for o in out], [[2, "", (("usage_error", 2), [])]] * 3)

    def test_sre_tools(self):
        def play(cli, home, env):
            rpc = self.mcp(cli, home, **env)
            try:
                tools = [t["name"] for t in rpc.call("tools/list")["tools"]]
                seen = [rpc.hello["instructions"], tools, rpc.call("resources/read", uri="traceway://knowledge/ai-sre")]
                for args in ({}, dict(project_id="p0"), dict(project_id="gone"), dict(page=2, page_size=100), dict(page=-1), dict(page_size=101),
                             dict(page=-1, project_id="gone")):
                    # Go names several unknown arguments in the order of its map.
                    seen += [rpc.call("tools/call", name=name, arguments=args) for name in ("get_ai_sre", "list_ai_sre_reports")
                             if name != "get_ai_sre" or len(args) < 2]
                for name, field, values in (("investigate_issue", "hash", [HASH, HASH.upper(), "xyz", "", 5]),
                                            ("set_ai_sre_enabled", "enabled", [True, False, "yes", None]),
                                            ("set_ai_sre_monthly_limit", "dollars", [12.39, 0.29, 0, 100000, 100000.5, -1, "5"])):
                    seen += [rpc.call("tools/call", name=name, arguments={field: v}) for v in values]
                    seen.append(rpc.call("tools/call", name=name, arguments={}))
                return seen
            finally:
                rpc.close()
        refusals = {"GET /status": (403, {}), "GET /runs": (500, dict(error="down")), "PUT ": (429, {}),
                    "POST /projects/p1/investigate": (422, dict(error="Connect a repository for this project first"))}
        for answers in (ANSWERS, {}, refusals):
            for keys in (("GO_CLI", "CLI"), ("GO_WRITE", "WRITE_CLI")):
                out, calls = self.sre(answers, play, keys)
                self.assertIn("URL", out[0])
                self.assertEqual("investigate_issue" in out[1], "GO_WRITE" in keys)
                if answers is ANSWERS:
                    self.assertEqual(out[3]["structuredContent"]["working"][0]["step"], "Testing the fix")
        self.sre(ANSWERS, play, project="")
        out, _ = self.sre(ANSWERS, play, cloud=False)
        self.assertNotIn("get_ai_sre", out[1])


if __name__ == "__main__":
    unittest.main()
