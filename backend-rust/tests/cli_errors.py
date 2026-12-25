"""Both CLIs and both MCP servers against one server: kinds of errors, exit codes and the confirmation
prompt must be the same (cli_contract.py)."""
import json
import os
import pty
import socket
import sqlite3
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from contextlib import closing
import cli_contract as contract
from mcp import Stdio, init
from server import AT, REGISTRATION, fresh, iso, metrics

EDITIONS = {False: ("GO_CLI", "CLI"), True: ("GO_WRITE", "WRITE_CLI")}


def closed_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Errors(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.org = self.c.register()["organizations"][0]["id"]
        self.url = f"http://127.0.0.1:{self.c.conn.port}"
        self.home = self.enterContext(tempfile.TemporaryDirectory())
        self.env = dict(PATH=os.environ["PATH"], HOME=self.home)
        for write in EDITIONS:
            subprocess.run([os.environ[EDITIONS[write][0]], "login", "--url", self.url, "--username",
                            REGISTRATION["email"], "--password-stdin"], input=REGISTRATION["password"] + "\n",
                           check=True, env=self.env, text=True, capture_output=True, timeout=10)
        self.files = self.enterContext(tempfile.TemporaryDirectory())

    def file(self, body):
        path = os.path.join(self.files, f"{len(os.listdir(self.files))}.json")
        with open(path, "w") as f:
            f.write(body if isinstance(body, str) else json.dumps(body))
        return path

    def run_cli(self, binary, args, stdin, env, tty):
        env = dict(self.env, **(env or {}))
        if not tty:
            p = subprocess.run([binary, *args], input=stdin or "", env=env, capture_output=True, text=True, timeout=20)
            return p.returncode, p.stdout, p.stderr
        master, slave = pty.openpty()
        try:
            p = subprocess.Popen([binary, *args], stdin=slave, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 env=env, text=True)
            os.close(slave)
            os.write(master, stdin.encode())
            out, err = p.communicate(timeout=20)
        finally:
            os.close(master)
        return p.returncode, out, err

    def same(self, write, *args, stdin=None, env=None, tty=False, project=True):
        """Run one command with both CLIs of an edition and return the exit code."""
        args = [*args, *(["--project", self.c.project] if project else [])]
        go, rust = [self.run_cli(os.environ[key], args, stdin, env, tty) for key in EDITIONS[write]]
        with self.subTest(args=args, write=write, tty=tty):
            self.assertEqual(contract.run(go, rust, args), [])
        return go[0]

    def mcp(self, write, calls, url=None, token=None):
        """Call tools on both MCP servers of an edition and compare every answer."""
        answers = []
        for key in EDITIONS[write]:
            rpc = Stdio(os.environ[key], url or self.url, token or self.c.token, self.c.project)
            try:
                rpc.call("initialize", **init())
                rpc.call("notifications/initialized")
                answers.append([rpc.call("tools/call", name=name, arguments=a) for name, a in calls])
            finally:
                rpc.close()
        for call, go, rust in zip(calls, *answers):
            with self.subTest(tool=call, write=write):
                self.assertEqual(contract.tool(go, rust), [])

    def state(self, write, **changes):
        path = os.path.join(self.home, ".local/state", "traceway-write" if write else "traceway", "state.json")
        with open(path) as f:
            data = json.load(f)
        data["profiles"]["default"].update(changes)
        with open(path, "w") as f:
            json.dump(data, f)

    def config(self, write, **changes):
        path = os.path.join(self.home, ".config", "traceway-write" if write else "traceway", "config.json")
        with open(path) as f:
            data = json.load(f)
        data["profiles"]["default"].update(changes)
        with open(path, "w") as f:
            json.dump(data, f)

    def page_body(self, **extra):
        return dict(name="Shop", slug="shop", checkIds=[1], **extra)

    def test_status_answers(self):
        team = self.file(dict(name="Support"))
        for output in [[], ["--output", "table"], ["--output", "yaml"]]:
            self.same(True, "teams", "create", "--organization", str(self.org), "--file", team, "--yes", *output)
        scoped = self.c.call("POST", "login", dict(email=REGISTRATION["email"], password=REGISTRATION["password"],
                                                   scope="traceway:write"))["token"]
        self.mcp(True, [("create_team", dict(organization_id=self.org, data=dict(name="Support")))], token=scoped)
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        self.c.call("POST", "synthetics/checks", dict(name="Shop", checkType="tcp", intervalSeconds=3600, enabled=False,
                    timeoutSeconds=3, failureThreshold=2, config=dict(host="127.0.0.1", port=1)), scoped=True, status=201)
        self.c.call("POST", f"organizations/{self.org}/status-pages", self.page_body(), status=201)
        stale = iso(AT)
        for output in [[], ["--output", "table"]]:
            for write, args in [
                (False, ["slos", "show", "999"]),
                (False, ["pages", "show", "999"]),
                (False, ["monitors", "show", "999"]),
                (False, ["schedules", "show", "999", "--organization", str(self.org)]),
                (False, ["teams", "list", "--organization", "999"]),
                (False, ["exceptions", "show", "0123456789abcdef"]),
                (True, ["teams", "update", "999", "--organization", str(self.org), "--file", team, "--yes"]),
                (True, ["pages", "ack", "999", "--yes"]),
                (True, ["monitors", "run", "999", "--yes"]),
                (True, ["alerts", "enable", "999", "--yes"]),
                (True, ["post-mortems", "update", "999", "--title", "x", "--yes"]),
                (True, ["status-pages", "update", "1", "--organization", str(self.org), "--yes",
                        "--file", self.file(self.page_body(expectedUpdatedAt=stale))]),
                (True, ["status-pages", "create", "--organization", str(self.org), "--yes",
                        "--file", self.file(dict(self.page_body(), slug="other", checkIds=[999]))]),
                (True, ["status-pages", "create", "--organization", str(self.org), "--yes",
                        "--file", self.file(self.page_body())]),
                (True, ["schedules", "timeline", "1", "--organization", str(self.org),
                        "--from", iso(AT), "--to", iso(AT + 3600)]),
            ]:
                self.same(write, *args, *output)
        self.mcp(False, [("get_slo", dict(id=999)), ("get_check", dict(id=999)), ("get_page", dict(id=999)),
                         ("list_teams", dict(organization_id=999)),
                         ("get_oncall_schedule", dict(organization_id=self.org, id=999))])
        self.mcp(True, [("update_team", dict(organization_id=self.org, id=999, data=dict(name="x"))),
                        ("acknowledge_page", dict(id=999)), ("run_check", dict(id=999)),
                        ("update_status_page", dict(organization_id=self.org, id=1,
                                                    data=self.page_body(expectedUpdatedAt=stale))),
                        ("create_status_page", dict(organization_id=self.org, data=dict(self.page_body(), slug="other",
                                                                                         checkIds=[999]))),
                        ("create_status_page", dict(organization_id=self.org, data=self.page_body()))])
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db:
            db.execute("DROP TABLE status_pages")
        for output in [[], ["--output", "table"]]:
            self.same(False, "status-pages", "list", "--organization", str(self.org), *output)
        self.mcp(False, [("list_status_pages", dict(organization_id=self.org))])
        self.mcp(True, [("delete_status_page", dict(organization_id=self.org, id=1))])

    def test_tag_values(self):
        """--tag takes a CSV record, as pflag's StringSlice does."""
        self.c.call("POST", "otel/v1/metrics", metrics(), token=self.c.ingest)
        for tags in [["room=A"], ["room=A,room=B"], ["room=A", "floor=1"], ['"room=A"'], ['"room=A,B"'], ['a"b=1'],
                     ['"a'], [""], ['"a=1"x'], ['"a""b=1"'], ["room=A,"], [" room=A"], ["room=A\nfloor=1"], ["a=1\r\n"]]:
            self.same(False, "metrics", "query", "--name", "temp", "--aggregation", "avg", "--from", iso(AT - 60),
                      "--to", iso(AT + 180), *[arg for tag in tags for arg in ("--tag", tag)])
            self.same(False, "post-mortems", "list", *[arg for tag in tags for arg in ("--tag", tag)])
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        def stored(key, args):
            return self.run_cli(os.environ[key], ["post-mortems", *args, "--yes", "--project", self.c.project], "", None, False)
        for tags in [['"disk, full",db'], ["a,b", "c"], ['"say ""hi"""']]:
            flags = [arg for tag in tags for arg in ("--tag", tag)]
            found = []
            for key in EDITIONS[True]:
                code, out, err = stored(key, ["create", "--title", "Outage", *flags])
                self.assertEqual(code, 0, err)
                key_id = str(json.loads(out)["id"])
                found.append(self.c.call("GET", "post-mortems/" + key_id, scoped=True)["tags"])
                for change in [["--title", "Later"], ["--tag", '"x,y",z'], ["--tag", ""]]:
                    code, out, err = stored(key, ["update", key_id, *change])
                    self.assertEqual(code, 0, err)
                    found[-1] = [found[-1], self.c.call("GET", "post-mortems/" + key_id, scoped=True)["tags"]]
            with self.subTest(tags=tags):
                self.assertEqual(*found)

    def test_organization_reads(self):
        """An organization's members need no selected project."""
        for write in EDITIONS:
            self.state(write, current_project_id="")
            for args in [["organization-members", "list", "--organization", str(self.org)],
                         ["organization-members", "list", "--organization", str(self.org), "--project", ""],
                         ["teams", "list", "--organization", str(self.org)], ["organization-members", "list"],
                         ["exceptions", "list"], ["exceptions", "list", "--project", ""]]:
                code = self.same(write, *args, project=False)
                self.assertEqual(code == 0, "--organization" in args, args)

    def test_credentials(self):
        port = closed_port()
        missing = "6f9d4d0a-4c55-4a56-9d0e-3f1f6f7a2b10"
        for output in [[], ["--output", "table"]]:
            self.same(False, "sessions", "show", missing, *output)
            self.same(False, "sessions", "show", missing, "--started-at", iso(AT), *output)
        self.mcp(False, [("get_session", dict(id=missing)), ("get_session", dict(id=missing, started_at=iso(AT)))])
        for write in EDITIONS:
            self.same(write, "login", "--url", self.url, "--username", REGISTRATION["email"], "--password-stdin",
                      stdin="wrong\n", project=False)
        self.mcp(False, [("list_projects", {}), ("list_slos", {})], token="bogus")
        self.mcp(True, [("create_team", dict(organization_id=self.org, data=dict(name="x")))], token="bogus")
        self.mcp(False, [("list_projects", {}), ("list_slos", {})], url=f"http://127.0.0.1:{port}")
        self.mcp(True, [("update_team", dict(organization_id=self.org, id=1, data=dict(name="x")))],
                 url=f"http://127.0.0.1:{port}")
        for write in EDITIONS:
            self.state(write, jwt="bogus", refresh_token="bogus")
            for output in [[], ["--output", "table"]]:
                self.same(write, "slos", "list", *output)
                self.same(write, "projects", "list", *output, project=False)
                self.same(write, "slos", "list", "--profile", "default", *output)
            self.state(write, credential_kind="pat", refresh_token="")
            self.same(write, "slos", "list")
            self.config(write, url=f"http://127.0.0.1:{port}")
            for output in [[], ["--output", "table"]]:
                self.same(write, "slos", "list", *output)
                self.same(write, "status-pages", "list", "--organization", "1", *output)

    def test_odd_server_answers(self):
        answer = {}

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                body = answer["body"].encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        url = f"http://127.0.0.1:{server.server_port}"
        home = self.enterContext(tempfile.TemporaryDirectory())
        for folder in ["traceway", "traceway-write"]:
            for base, data in [(".config", dict(url=url)), (".local/state", dict(jwt="x", credential_kind="pat"))]:
                os.makedirs(os.path.join(home, base, folder))
                with open(os.path.join(home, base, folder, ("config" if base == ".config" else "state") + ".json"), "w") as f:
                    json.dump(dict(profiles=dict(default=data)), f)
        for body in ["[]", '"x"', "5", "true"]:
            answer["body"] = body
            for output in [[], ["--output", "table"]]:
                self.same(True, "post-mortems", "update", "1", "--title", "x", "--yes", *output, env=dict(HOME=home))
            self.mcp(True, [("update_post_mortem", dict(id=1, title="x"))], url=url, token="x")

    def test_mcp_environment(self):
        for write in EDITIONS:
            for env, args in [(dict(TRACEWAY_URL=self.url), []), (dict(TRACEWAY_TOKEN="x"), []),
                              (dict(TRACEWAY_URL="", TRACEWAY_TOKEN=""), ["--profile", "p"]),
                              (dict(TRACEWAY_URL=self.url, TRACEWAY_TOKEN="tww_x"), []),
                              (dict(TRACEWAY_URL=self.url, TRACEWAY_TOKEN="x"), ["--profile", "p"]),
                              (dict(TRACEWAY_URL=self.url), ["--profile", "p"]),
                              (dict(TRACEWAY_URL=self.url), ["--profile", ""])]:
                self.same(write, "mcp", *args, env=env, project=False)
        for key in EDITIONS[False]:
            rpc = Stdio.__new__(Stdio)
            rpc.home, rpc.seq = tempfile.TemporaryDirectory(), 0
            rpc.process = subprocess.Popen([os.environ[key], "mcp", "--project", self.c.project], stdin=subprocess.PIPE,
                                           stdout=subprocess.PIPE, text=True, env=dict(
                                               PATH=os.environ["PATH"], HOME=rpc.home.name, TRACEWAY_URL=self.url,
                                               TRACEWAY_TOKEN=self.c.token,
                                               TRACEWAY_PROJECT="00000000-0000-0000-0000-000000000000"))
            try:
                rpc.call("initialize", **init())
                rpc.call("notifications/initialized")
                self.assertEqual(rpc.call("tools/call", name="list_slos", arguments={})["content"][0]["text"],
                                 '{"slos":[]}', key)
            finally:
                rpc.close()

    def test_legacy_config(self):
        """A config in the old single-file shape is migrated into a state file by every command
        that reads the config; the read CLI's projects use reads the state only, while the write
        CLI reads the config on every start to decide whether to show its Cloud commands."""
        for write in EDITIONS:
            folder = "traceway-write" if write else "traceway"
            for steps in [[["projects", "list"]], [["slos", "list", "--project", self.c.project]],
                          [["projects", "use", "other"], ["projects", "list"]],
                          [["profiles", "list"]], [["logout"], ["projects", "list"]], [["version"]], [["nope"]]]:
                seen = []
                for key in EDITIONS[write]:
                    home = self.enterContext(tempfile.TemporaryDirectory())
                    os.makedirs(os.path.join(home, ".config", folder))
                    with open(os.path.join(home, ".config", folder, "config.json"), "w") as f:
                        json.dump(dict(current_profile="default", profiles=dict(
                            default=dict(url=self.url, username="owner", jwt=self.c.token, current_project_id=self.c.project),
                            spare=dict(url=self.url, username="spare"))), f)
                    outputs = []
                    for step in steps:
                        code, out, err = self.run_cli(os.environ[key], step, "", dict(HOME=home), False)
                        outputs.append((code, out, err))
                    files = {}
                    for base, name in [(".config", "config.json"), (".local/state", "state.json")]:
                        path = os.path.join(home, base, folder, name)
                        files[name] = None
                        if os.path.exists(path):
                            with open(path) as f:
                                files[name] = json.load(f)
                    seen.append((outputs, files))
                with self.subTest(steps=steps, write=write):
                    self.maxDiff = None
                    self.assertEqual(seen[0][1], seen[1][1])
                    for go, rust in zip(seen[0][0], seen[1][0]):
                        self.assertEqual(contract.run(go, rust), [])

    def test_unreadable_profile_files(self):
        for write in EDITIONS:
            folder = "traceway-write" if write else "traceway"
            for kind, base in [("state", ".local/state"), ("config", ".config")]:
                path = os.path.join(self.home, base, folder, kind + ".json")
                with open(path) as f:
                    good = f.read()
                for bad in ['{"profiles":{"default":"x"}}', '{}', '{"profiles":{"default":5}}', '{"profiles":5}', "[",
                            '{"profiles":{"default":{"jwt":5}}}', '{"profiles":{"default":{"url":[]}}}',
                            '{"profiles":{"default":{"token_expires_at":1.5}}}', '{"current_profile":3}']:
                    with open(path, "w") as f:
                        f.write(bad)
                    for output in [[], ["--output", "table"]]:
                        self.same(write, "projects", "use", "abc", *output, project=False)
                        self.same(write, "projects", "list", *output, project=False)
                        self.same(write, "slos", "list", *output)
                    self.same(write, "mcp", project=False)
                # Go reads null as an empty value and ignores the case of keys; neither CLI ever writes these.
                for bad, code in [('null', 2), ('{"profiles":null}', 2), ('{"profiles":{"default":null}}', 2),
                                  ('{"Profiles":{"default":5}}', 4)]:
                    with open(path, "w") as f:
                        f.write(bad)
                    with self.subTest(bad=bad, kind=kind, write=write):
                        answer = self.run_cli(os.environ[EDITIONS[write][1]], ["projects", "list"], None, None, False)
                        self.assertEqual(answer[0], code, answer)
                with open(path, "w") as f:
                    f.write(good)

    def test_explains_the_command_line(self):
        """Go is silent about most of these; test_arguments compares the exit codes."""
        for args, words in [(["pages", "list", "--status", "zz"], ["--status", "active", "open", "acknowledged", "resolved"]),
                            (["-o", "xml", "pages", "list"], ["--output", "json", "yaml", "table"]),
                            (["pages", "list", "extra"], ["extra"]), (["pages", "list", "--nope"], ["--nope"]),
                            (["pages", "list", "--page", "x"], ["--page", "'x'"]), (["pages", "show"], ["<ID>"]),
                            (["nope"], ["nope"])]:
            for write in EDITIONS:
                code, out, err = self.run_cli(os.environ[EDITIONS[write][1]], args, None, None, False)
                with self.subTest(args=args, write=write):
                    report = json.loads(err)
                    self.assertEqual((code, out, report["error"], report["exit_code"]), (2, "", "usage_error", 2))
                    self.assertEqual([word for word in words if word not in report["message"]], [])
        self.same(False, "pages", "list", "--status", "zz")
        self.same(False, "pages", "list", "--status", "open", "--status", "resolved", "--page-size", "0", "--page-size", "5")

    def test_arguments(self):
        org = ["--organization", str(self.org)]
        team = self.file(dict(name="Support"))
        cases = [
            ["teams", "update"], ["teams", "update", "0", *org, "--file", team],
            ["teams", "update", "x", *org, "--file", team], ["teams", "update", "-1", *org, "--file", team],
            ["teams", "update", "1", *org], ["teams", "delete", "0", *org], ["teams", "delete", "1", "2", *org],
            ["teams", "create", *org, "--file", team, "extra"],
            ["teams", "create", "--file", team], ["teams", "create", "--organization", "0", "--file", team],
            ["teams", "create", "--organization", "x", "--file", team],
            ["teams", "set-members", "0", *org, "--file", team],
            ["schedules", "delete-override", "1", "0", *org], ["schedules", "delete-override", "0", "1", *org],
            ["schedules", "delete-override", "1", *org],
            ["schedules", "timeline", "1", *org], ["schedules", "timeline", "1", *org, "--from", iso(AT)],
            ["slos", "show", "0"], ["slos", "series", "0", "--file", team], ["slos", "delete", "abc"],
            ["monitors", "delete", "0"], ["channels", "test", "0"], ["contact-methods", "verify", "0", "--file", team],
            ["teams", "validate"], ["teams", "validate", "frob"], ["teams", "validate", "update", "--file", team],
            ["teams", "validate", "update", "0", "--file", team], ["teams", "validate", "update", "1", "2", "--file", team],
            ["teams", "validate", "create", "1", "--file", team], ["teams", "validate", "create", "--file", team],
            ["teams", "validate", "create", *org, "--file", team], ["teams", "validate", "update", "1", *org],
            ["schedules", "validate", "delete-override", "1", "0", *org, "--file", team],
            ["schedules", "validate", "create-override", "1", *org, "--file", team],
            ["status-pages", "validate", "delete", "1", *org, "--file", team],
            ["pages", "ack"], ["pages", "ack", "0"], ["pages", "ack", "x"], ["pages", "resolve", "0"],
            ["alerts", "enable", "0"], ["alerts", "disable", "x"], ["alerts", "snooze", "0"],
            ["alerts", "snooze", "1", "--minutes", "0"], ["alerts", "snooze", "1", "--minutes", "x"],
            ["alerts", "snooze", "1", "--minutes", "-1"],
            ["monitors", "run", "0"], ["monitors", "run"],
            ["post-mortems", "update", "0", "--title", "x"], ["post-mortems", "create"],
            ["opamp", "rules", "delete", "0"], ["opamp", "rules", "reorder"], ["opamp", "rules", "reorder", "x"],
            ["exceptions", "archive"], ["exceptions", "unarchive"],
            ["dashboards", "embed", "0"], ["tokens", "create"], ["tokens", "create", "--name", " "],
            ["tokens", "create", "--name", "x", "--expires-in-days", "0"], ["tokens", "create", "--name", "x" * 101],
            ["tokens", "create", "--name", "x", "--expires-in-days", "4000"],
            ["dashboards", "embed", "1", "--timeframe", "0d"], ["dashboards", "embed", "1", "--from", "x"],
            ["dashboards", "embed", "1", "--from", iso(AT)], ["dashboards", "embed", "1", "--tag", "x"],
            ["dashboards", "embed", "1", "--tag", "x="], ["dashboards", "embed", "1", "--tag", "__name__=x"],
            ["dashboards", "embed", "1", "--theme", "blue"], ["dashboards", "embed", "1", "--expires-in-days", "91"],
            ["dashboards", "embed", "1", "--timeframe", "7d", "--from", iso(AT), "--to", iso(AT + 60)],
            ["dashboards", "embed", "1", "--expires-in-days", "2", "--expires-at", iso(AT)],
            ["dashboards", "embed", "1", "--from", iso(AT + 60), "--to", iso(AT)],
            ["dashboards", "export", "0"], ["post-mortems", "show", "x"],
            ["post-mortems", "update", "1"], ["post-mortems", "update", "1", "--incident", "2", "--unlink-incident"],
            ["post-mortems", "update", "1", "--content-file", team], ["post-mortems", "update", "1", "--content-file", "/nope"],
            ["post-mortems", "create", "--title", "x", "--content-file", "/nope"],
            ["opamp", "rules", "update", "0", "--file", team, "--expected-updated-at", iso(AT)],
            ["opamp", "rules", "update", "1", "--file", self.file(dict(name="x", conditions={}, settings={})),
             "--expected-updated-at", "yesterday"],
            ["opamp", "rules", "create", "--file", team], ["opamp", "rules", "create", "--file", self.file(dict(name=1))],
            ["opamp", "rules", "create", "--file", self.file(dict(name="x", other=1))],
            ["opamp", "rules", "create", "--file", self.file([])],
            ["teams", "create", *org, "--file", "/nope"], ["teams", "create", *org, "--file", self.file("")],
            ["teams", "create", *org, "--file", self.file("{")], ["teams", "create", *org, "--file", self.file("{}{}")],
            ["teams", "create", *org, "--file", self.file("[1,]")], ["teams", "create", *org, "--file", self.file("1x")],
            ["teams", "create", *org, "--file", self.file('{"a":tru}')], ["teams", "create", *org, "--file", self.file('"\\q"')],
            ["endpoints", "mark-slow"], ["endpoints", "mark-slow", "GET /x", "--offset-ms", "-1"],
        ]
        for args in cases:
            for output in [[], ["--output", "table"]]:
                self.same(True, *args, *output)
        for args in [["teams", "validate", "update", "0", "--file", team], ["teams", "update", "0", *org, "--file", team],
                     ["slos", "show", "0"], *[["logs", "query", *r] for r in [
                         ["--since", "1w"], ["--since", "7d2h"], ["--since", "0d"], ["--since", "x"], ["--since", "-1h"],
                         ["--from", "x", "--to", "y"], ["--from", iso(AT)], ["--since", "1h", "--from", iso(AT)],
                         ["--from", iso(AT + 60), "--to", iso(AT)], ["--since", "1h30m", "--search", "missing"]]]]:
            for output in [[], ["--output", "table"]]:
                self.same(False, *args, *output)
        self.mcp(True, [
            ("acknowledge_page", dict(id=0)), ("acknowledge_page", {}), ("resolve_page", dict(id=-1)),
            ("set_notification_rule_enabled", dict(id=0, enabled=True)),
            ("snooze_notification_rule", dict(id=1, duration_minutes=-1)), ("snooze_notification_rule", dict(id=0)),
            ("run_check", dict(id=0)), ("create_post_mortem", dict(title="")), ("create_post_mortem", dict(title=" ")),
            ("update_post_mortem", dict(id=0)), ("update_post_mortem", dict(id=1, content_md="x")),
            ("update_post_mortem", dict(id=1, incident_id=2, unlink_incident=True)),
            ("set_slow_endpoint", dict(endpoint="")), ("create_dashboard_embed", dict(id=0)),
            ("create_dashboard_embed", dict(id=1, timeframe="0d")), ("create_read_token", dict(name="")),
            ("import_dashboards", dict(data=[])), ("delete_sdk_config_rule", dict(id=0)),
            ("reorder_sdk_config_rules", dict(ids=[0])),
            ("create_dashboard_embed", dict(id=1, **{"from": "x"})), ("create_dashboard_embed", dict(id=1, expires_at="x")),
            ("create_dashboard_embed", dict(id=1, tag_filters={"a": ""})), ("create_dashboard_embed", dict(id=1, theme="x")),
            ("create_dashboard_embed", dict(id=1, expires_in_days=91)),
            ("create_dashboard_embed", dict(id=1, **{"from": iso(AT)})),
            ("create_sdk_config_rule", dict(name=" ", conditions={}, settings={})),
            ("update_sdk_config_rule", dict(id=1, name="x", conditions={}, settings={}, expected_updated_at="x")),
            ("update_sdk_config_rule", dict(id=0, name="x", conditions={}, settings={})),
        ])
        self.mcp(False, [("get_check", dict(id=0)), ("get_page", dict(id=0)), ("get_post_mortem", dict(id=0)),
                         ("export_dashboard", dict(id=0))])

    def test_bodies(self):
        bodies = [
            ("teams", "create", "[]"), ("teams", "create", "null"), ("teams", "create", "{}"),
            ("teams", "create", dict(name="")), ("teams", "create", dict(name=" ")), ("teams", "create", dict(name=1)),
            ("teams", "create", dict(name="x", bogus=1)), ("teams", "create", dict(name=None)),
            ("teams", "create", dict(name="x", memberUserIds=[0])), ("teams", "create", dict(name="x", memberUserIds="x")),
            ("teams", "create", dict(name="x", projectIds=[""])), ("teams", "create", dict(name="x", projectIds=[1])),
            ("teams", "set-members", dict(userIds=None)), ("teams", "set-projects", {}),
            ("channels", "create", dict(name="x", channelType="email", config=[])),
            ("channels", "create", dict(name="x", channelType="", config={})),
            ("channels", "create", dict(name="x", channelType="email", config={}, enabled="yes")),
            ("alerts", "create", dict(name="x", channelId=0, ruleType="new_error", config={})),
            ("alerts", "create", dict(name="x", channelId=1, ruleType="new_error", config={}, cooldownMinutes=-1)),
            ("alerts", "create", dict(name="x", channelId=1.5, ruleType="new_error", config={})),
            ("schedules", "create", dict(teamId=1, name="x", timezone="", definition={})),
            ("schedules", "create-override", dict(userId=1, startAt="x", endAt="y")),
            ("schedules", "create-override", dict(userId=1, startAt=iso(AT + 60), endAt=iso(AT))),
            ("escalation-policies", "create", dict(name="x", definition="x")),
            ("contact-methods", "update", {}), ("contact-methods", "verify", dict(code="12345")),
            ("contact-methods", "verify", dict(code="12345a")), ("contact-methods", "create", dict(methodType="email")),
            ("notification-chains", "replace", dict(high=[], low=None)),
            ("notification-chains", "replace", dict(high=[dict(contactMethodId=1, delayMinutes=500)], low=[])),
            ("notification-chains", "replace", dict(high=[dict(contactMethodId=1, other=1)], low=[])),
            ("notification-chains", "replace", dict(high="x", low=[])),
            ("notification-history", "list", dict(pagination=dict(page=0, pageSize=10))),
            ("monitors", "create", dict(name="x", checkType="http", intervalSeconds=10, timeoutSeconds=3,
                                        failureThreshold=2, config={})),
            ("monitors", "create", dict(name="x", checkType="http", intervalSeconds=60, timeoutSeconds=0,
                                        failureThreshold=2, config={})),
            ("monitors", "update", dict(name="x", intervalSeconds=60, timeoutSeconds=3, failureThreshold=11)),
            ("slos", "create", dict(name="x", sliKind="frob", sliConfig={}, targetPercent=99, windowDays=30)),
            ("slos", "create", dict(name="x", sliKind="metric", sliConfig={}, targetPercent=99, windowDays=30)),
            ("slos", "create", dict(name="x", sliKind="task", sliConfig=dict(other=1), targetPercent=99, windowDays=30)),
            ("slos", "create", dict(name="x", sliKind="task", sliConfig={}, targetPercent=100, windowDays=30)),
            ("slos", "create", dict(name="x", sliKind="task", sliConfig={}, targetPercent=99, windowDays=14)),
            ("slos", "create", dict(name="x", sliKind="metric", sliConfig={}, targetPercent=99, windowDays=30,
                                    bucketMinutes=2)),
            ("slos", "series", dict(fromDate=iso(AT + 60), toDate=iso(AT))),
            ("slos", "series", dict(fromDate=iso(AT), toDate=iso(AT + 60), intervalMinutes=0)),
            ("slos", "preview", dict(sliKind="task", sliConfig={}, name="x")),
            ("status-pages", "create", dict(name="x", slug="abc", checkIds=[])),
            ("status-pages", "create", dict(name="x", slug="abc", checkIds=[0])),
            ("status-pages", "create", dict(name="x", slug="abc", checkIds=[1], isPublic="yes")),
            ("status-pages", "create", dict(name="", slug="abc", checkIds=[1])),
            ("status-pages", "update", dict(name="x", slug="abc", checkIds=[1], expectedUpdatedAt="yesterday")),
            ("status-pages", "update", dict(name="x", slug="abc", checkIds=[1])),
        ]
        for resource, action, body in bodies:
            org = ["--organization", str(self.org)] if resource in ("teams", "schedules", "escalation-policies",
                                                                   "status-pages") else []
            ids = {"update": ["1"], "set-members": ["1"], "set-projects": ["1"], "create-override": ["1"],
                   "verify": ["1"], "series": ["1"]}.get(action, [])
            path = self.file(body)
            self.same(True, resource, action, *ids, *org, "--file", path, "--yes")
            self.same(False, resource, "validate", action, *ids, *org, "--file", path)
            tool = None
            if resource in ("teams", "status-pages") and action in ("create", "update"):
                tool = f"{action}_{resource.replace('-', '_')[:-1]}"
            if tool:
                data = json.loads(path and open(path).read())
                args = dict(organization_id=self.org, data=data, **({"id": 1} if action == "update" else {}))
                if isinstance(data, dict):
                    self.mcp(True, [(tool, args)])
        self.mcp(True, [
            ("create_team", dict(organization_id=0, data=dict(name="x"))),
            ("create_team", dict(organization_id=-1, data=dict(name="x"))),
            ("update_team", dict(organization_id=self.org, id=0, data=dict(name="x"))),
            ("update_team", dict(organization_id=self.org, data=dict(name="x"))),
            ("delete_oncall_override", dict(organization_id=self.org, id=1, child_id=0)),
            ("delete_oncall_override", dict(organization_id=self.org, id=1)),
            ("create_team", dict(organization_id=self.org)),
            ("create_team", dict(organization_id=self.org, data={})),
            ("delete_team", dict(organization_id=self.org, id=1, data=dict(name="x"))),
            ("get_oncall_timeline", dict(organization_id=self.org, id=1, **{"from": "x", "to": "y"})),
        ])
        self.mcp(False, [("list_teams", dict(organization_id=0)), ("list_teams", {}),
                         ("get_slo", dict(id=0)), ("get_slo", {})])

    def test_confirmation(self):
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        org = ["--organization", str(self.org)]
        team = self.file(dict(name="Support"))
        page = self.file(dict(name="Shop", slug="shop", checkIds=[1], isPublic=True, customDomain=" Status.Example "))
        cases = [
            ["teams", "create", *org, "--file", team], ["teams", "update", "1", *org, "--file", team],
            ["teams", "delete", "1", *org], ["teams", "set-members", "1", *org, "--file", self.file(dict(userIds=[1]))],
            ["status-pages", "create", *org, "--file", page], ["status-pages", "delete", "1", *org],
            ["status-pages", "create", *org, "--file", self.file(dict(name="Shop", slug="shop", checkIds=[1]))],
            ["slos", "delete", "1"], ["slos", "update", "1", "--file", self.file(dict(name="x", sliKind="task",
                sliConfig={}, targetPercent=99, windowDays=30))],
            ["monitors", "delete", "1"], ["channels", "delete", "1"], ["channels", "test", "1"],
            ["contact-methods", "create", "--file", self.file(dict(methodType="email", config={}))],
            ["contact-methods", "resend-code", "1"], ["notification-chains", "replace",
                                                      "--file", self.file(dict(high=[], low=[]))],
            ["schedules", "delete-override", "1", "2", *org],
            ["pages", "ack", "1"], ["pages", "resolve", "1"], ["pages", "resolve", "1", "--archive-issue"],
            ["alerts", "enable", "1"], ["alerts", "disable", "1"], ["alerts", "snooze", "1"],
            ["alerts", "snooze", "1", "--minutes", "0"], ["monitors", "run", "1"],
            ["post-mortems", "create", "--title", "Outage"], ["post-mortems", "update", "1", "--title", "x"],
            ["opamp", "rules", "delete", "1"], ["opamp", "rules", "reorder", "2", "1"],
            ["exceptions", "archive", "0123456789abcdef"], ["exceptions", "unarchive", "0123456789abcdef", "fedcba9876543210"],
            ["dashboards", "embed", "1"], ["dashboards", "embed", "1", "--expires-in-days", "1"],
            ["dashboards", "embed", "1", "--expires-in-days", "3", "--timeframe", "7d", "--tag", "a=b", "--theme", "light"],
            ["dashboards", "embed", "1", "--expires-at", "2027-01-01T10:00:00+02:00"],
            ["dashboards", "import", "--file", self.file(dict(name="x", widgets=[]))],
            ["dashboards", "import", "--mode", "upsert", "--file", self.file(dict(name="x <y>", widgets=[]))],
            ["opamp", "rules", "create", "--file", self.file(dict(name="A&B", enabled=True, conditions={},
                                                                  settings=dict(schemaVersion=1)))],
            ["opamp", "rules", "update", "3", "--expected-updated-at", iso(AT),
             "--file", self.file(dict(name="x", conditions=dict(all=[]), settings={}))],
            ["post-mortems", "create", "--title", "Outage \"one\""], ["tokens", "create", "--name", "laptop"], ["tokens", "create", "--name", " ci <x> ", "--expires-in-days", "30"],
            ["endpoints", "mark-slow", "GET /orders", "--offset-ms", "250"], ["endpoints", "mark-slow", "GET /orders"],
        ]
        for args in cases:
            self.same(True, *args)
            self.same(True, *args, "--output", "table")
            self.same(True, *args, stdin="n\n", tty=True)
            self.same(True, *args, stdin="\n", tty=True)
        for answer in ["yes\n", " Y \n", "y\x04\x04"]:
            self.same(True, "pages", "ack", "999", stdin=answer, tty=True)
            self.same(True, "teams", "delete", "9", *org, stdin=answer, tty=True)
        for value in ["1", "yes", "TRUE", "no"]:
            self.same(True, "teams", "delete", "9", *org, env=dict(TRACEWAY_ASSUME_YES=value))


if __name__ == "__main__":
    unittest.main()
