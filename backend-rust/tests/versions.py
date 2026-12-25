"""Every place a build names its version, and how the CLI identifies itself to the API."""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
import subprocess
import threading
import unittest

from mcp import Stdio, init
from server import fresh


class Api(BaseHTTPRequestHandler):
    seen = []

    def log_message(self, *args):
        pass

    def answer(self):
        self.rfile.read(int(self.headers.get("Content-Length") or 0))
        Api.seen.append((self.command, self.path.split("?")[0], {k.lower(): v for k, v in self.headers.items()}))
        body = b'{"data":[],"pagination":{"page":1,"pageSize":10,"total":0,"totalPages":0}}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    do_GET = do_POST = answer


class Versions(unittest.TestCase):
    def test_server(self):
        with fresh() as c:
            c.register()
            c.conn.request("GET", "/version")
            res = c.conn.getresponse()
            self.assertEqual((res.status, json.loads(res.read())), (200, {"version": "0.0.1"}))
            headers = {"Authorization": "Bearer " + c.token, "Content-Type": "application/json",
                       "Accept": "application/json, text/event-stream"}
            c.conn.request("POST", "/mcp", json.dumps(dict(jsonrpc="2.0", id=1, method="initialize",
                           params=init())), headers)
            raw = c.conn.getresponse().read().decode()
            hello = json.loads(next(s[5:] for s in raw.splitlines() if s.startswith("data:")))["result"]
            self.assertEqual(hello["serverInfo"], dict(name="traceway", title="Traceway", version="0.0.1"))

    def test_cli(self):
        api = HTTPServer(("127.0.0.1", 0), Api)
        threading.Thread(target=api.serve_forever, daemon=True).start()
        self.addCleanup(api.server_close)
        self.addCleanup(api.shutdown)
        for name, key in [("traceway", "CLI"), ("traceway-write", "WRITE_CLI")]:
            binary = os.environ[key]

            def run(*args):
                return subprocess.run([binary, *args], env=dict(PATH=os.environ["PATH"], HOME="/nonexistent"),
                                      text=True, capture_output=True, timeout=15).stdout
            self.assertEqual(run("--version"), f"{name} version dev\n")
            self.assertEqual(run("version"), '{"version":"dev"}\n')
            Api.seen.clear()
            rpc = Stdio(binary, f"http://127.0.0.1:{api.server_port}", "twp_unused",
                        "00000000-0000-0000-0000-000000000001")
            self.addCleanup(rpc.close)
            self.assertEqual(rpc.call("initialize", **init())["serverInfo"],
                             dict(name="traceway", title="Traceway", version="dev"))
            rpc.call("notifications/initialized")
            rpc.call("tools/call", name="list_projects", arguments={})
            rpc.call("tools/call", name="list_exceptions", arguments={})
            self.assertEqual([(m, p) for m, p, _ in Api.seen],
                             [("GET", "/api/projects"), ("POST", "/api/exception-stack-traces")])
            for _, _, headers in Api.seen:
                self.assertEqual({k: headers.get(k) for k in ["user-agent", "accept", "content-type"]},
                                 {"user-agent": "traceway-cli/0.1", "accept": "application/json",
                                  "content-type": "application/json"})


if __name__ == "__main__":
    unittest.main()
