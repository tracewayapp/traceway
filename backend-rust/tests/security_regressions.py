"""End-to-end regression tests for security, query, sandbox, DWARF, MCP, and CLI fixes."""
import base64
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import pty
import select
import shutil
import struct
import subprocess
import tempfile
from threading import Thread
import time
import unittest
from urllib.parse import parse_qs, urlencode, urlsplit
import zlib

import issues
from server import AT, PAGE, REGISTRATION, fresh, iso, logs as make_logs, serve


def make_bomb_elf(uncompressed_size):
    comp = zlib.compressobj(level=9)
    chunks = []
    remaining = uncompressed_size
    block = b"\x00" * (1 << 20)
    while remaining > 0:
        n = min(remaining, len(block))
        chunks.append(comp.compress(block[:n]))
        remaining -= n
    chunks.append(comp.flush())
    zdata = b"".join(chunks)

    debug_info_body = struct.pack("<IIQQ", 1, 0, uncompressed_size, 1) + zdata
    build_id = bytes.fromhex("deadbeefcafebabe1234567890abcdef")
    note_body = struct.pack("<III", 4, len(build_id), 3) + b"GNU\x00" + build_id
    shstrtab = b"\x00.shstrtab\x00.note.gnu.build-id\x00.debug_info\x00"

    ehdr_size = 64
    off_shstr = ehdr_size
    off_note = off_shstr + len(shstrtab)
    off_dbg = off_note + len(note_body)
    off_shdr = (off_dbg + len(debug_info_body) + 7) & ~7

    e_ident = b"\x7fELF\x02\x01\x01" + b"\x00" * 9
    ehdr = struct.pack(
        "<16sHHIQQQIHHHHHH",
        e_ident, 3, 62, 1, 0, 0, off_shdr, 0, ehdr_size, 0, 0, 64, 4, 1,
    )

    def shdr(name, typ, flags, off, size, align=1):
        return struct.pack("<IIQQQQIIQQ", name, typ, flags, 0, off, size, 0, 0, align, 0)

    sh_null = shdr(0, 0, 0, 0, 0, 0)
    sh_shstr = shdr(1, 3, 0, off_shstr, len(shstrtab), 1)
    sh_note = shdr(11, 7, 2, off_note, len(note_body), 4)
    sh_dbg = shdr(30, 1, 0x800, off_dbg, len(debug_info_body), 1)

    pad = b"\x00" * (off_shdr - (off_dbg + len(debug_info_body)))
    return ehdr + shstrtab + note_body + debug_info_body + pad + sh_null + sh_shstr + sh_note + sh_dbg


def multipart(fields, files):
    boundary = "----TracewayTestBoundary7MA4YWxkTrZu0gW"
    out = []
    for k, v in fields.items():
        out.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode())
    for k, (fname, data) in files.items():
        out.append(
            f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"; filename="{fname}"\r\n'
            f"Content-Type: application/octet-stream\r\n\r\n".encode()
            + data
            + b"\r\n"
        )
    out.append(f"--{boundary}--\r\n".encode())
    return b"".join(out), f"multipart/form-data; boundary={boundary}"


def cli_login(binary, port, env):
    p = subprocess.run(
        [binary, "login", "--url", f"http://127.0.0.1:{port}", "--username", REGISTRATION["email"], "--password-stdin"],
        input=REGISTRATION["password"] + "\n",
        text=True,
        capture_output=True,
        env=env,
    )
    assert p.returncode == 0, f"login failed: {p.stderr} {p.stdout}"


class MockOidc(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send_json(self, data):
        body = json.dumps(data).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/userinfo":
            self.send_json(self.server.userinfo)
        else:
            u = self.server.url
            self.send_json(dict(
                issuer=u,
                authorization_endpoint=u + "/login",
                token_endpoint=u + "/token",
                userinfo_endpoint=u + "/userinfo",
            ))

    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        claims = dict(
            iss=self.server.url,
            sub=self.server.userinfo["sub"],
            aud="web",
            exp=int(time.time()) + 600,
            iat=int(time.time()),
        )
        enc = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=")
        jwt = enc(json.dumps(dict(alg="HS256", typ="JWT")).encode()) + b"." + enc(json.dumps(claims).encode())
        sig = enc(hmac.digest(self.server.secret.encode(), jwt, hashlib.sha256))
        self.send_json(dict(access_token="tok", token_type="Bearer", expires_in=600, id_token=(jwt + b"." + sig).decode()))


class SecurityRegressions(unittest.TestCase):
    def test_traceql_depth_bypass_refused(self):
        with fresh() as c:
            c.register()
            q = "{ .# || " + ("!" * 12000) + "true } | count_over_time()"
            body = json.dumps({
                "from": iso(AT - 60),
                "to": iso(AT + 60),
                "queries": [{"id": "q1", "type": "traceql", "query": q}],
            }).encode()
            c.conn.request(
                "POST",
                f"/api/metrics/query?projectId={c.project}",
                body,
                {"Authorization": "Bearer " + c.token, "Content-Type": "application/json"},
            )
            r = c.conn.getresponse()
            r.read()
            self.assertIsNone(c.process.poll())
            self.assertIn(r.status, (400, 422))

    def test_sso_callback_ignores_untrusted_forwarded_headers(self):
        secret = "sso-secret-" * 4
        issuer = ThreadingHTTPServer(("127.0.0.1", 0), MockOidc)
        issuer.url = f"http://127.0.0.1:{issuer.server_port}"
        issuer.secret = secret
        issuer.userinfo = dict(sub="u1", email="u1@example.net", email_verified=True, name="U1")
        self.addCleanup(issuer.server_close)
        self.addCleanup(issuer.shutdown)
        Thread(target=issuer.serve_forever, daemon=True).start()

        with fresh(
            APP_BASE_URL=None,
            TRUSTED_PROXIES="10.0.0.0/8",
            OIDC_CLIENT_ID="web",
            OIDC_CLIENT_SECRET=secret,
            OIDC_DISCOVERY_URL=issuer.url + "/discovery",
        ) as c:
            for proto in ("https", "javascript"):
                c.conn.request(
                    "GET",
                    "/api/auth/callback/oidc?code=bad&state=bad",
                    headers={"X-Forwarded-Host": "evil.example", "X-Forwarded-Proto": proto},
                )
                r = c.conn.getresponse()
                r.read()
                self.assertEqual(r.getheader("Location"), "/login?error=oauth_failed")

    def test_sso_refuses_unverified_email_link(self):
        secret = "sso-secret-" * 4
        issuer = ThreadingHTTPServer(("127.0.0.1", 0), MockOidc)
        issuer.url = f"http://127.0.0.1:{issuer.server_port}"
        issuer.secret = secret
        issuer.userinfo = dict(
            sub="attacker-sub",
            email=REGISTRATION["email"],
            email_verified=False,
            name="Attacker",
        )
        self.addCleanup(issuer.server_close)
        self.addCleanup(issuer.shutdown)
        Thread(target=issuer.serve_forever, daemon=True).start()

        with fresh(
            OIDC_CLIENT_ID="web",
            OIDC_CLIENT_SECRET=secret,
            OIDC_DISCOVERY_URL=issuer.url + "/discovery",
        ) as c:
            c.register()
            c.conn.request("GET", "/api/auth/start/oidc")
            r = c.conn.getresponse()
            r.read()
            cookie = r.getheader("Set-Cookie").split(";")[0]
            state = parse_qs(urlsplit(r.getheader("Location")).query)["state"][0]
            c.conn.request(
                "GET",
                "/api/auth/callback/oidc?" + urlencode(dict(state=state, code="ok")),
                headers={"Cookie": cookie},
            )
            r = c.conn.getresponse()
            r.read()
            self.assertNotIn("/auth/callback#token=", r.getheader("Location") or "")

    def test_contact_method_blocks_private_redirect_at_send_time(self):
        hits = []

        class Target(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                hits.append(self.path)
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")

        srv = ThreadingHTTPServer(("127.0.0.1", 0), Target)
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        Thread(target=srv.serve_forever, daemon=True).start()

        server_bin = os.environ["SERVER"]
        with tempfile.TemporaryDirectory() as d:
            secret = "k" * 32
            with serve(server_bin, Path(d), secret, settings=dict(ALLOW_PRIVATE_NOTIFICATION_TARGETS="true")) as c:
                c.register()
                cm = c.call(
                    "POST",
                    "contact-methods",
                    dict(
                        methodType="slack",
                        label="mine",
                        config=dict(webhookUrl=f"http://127.0.0.1:{srv.server_port}/hook"),
                    ),
                    status=201,
                )
                cm_id, token = cm["id"], c.token
            with serve(server_bin, Path(d), secret, settings=dict(ALLOW_PRIVATE_NOTIFICATION_TARGETS="false")) as c:
                c.token = token
                c.call("POST", f"contact-methods/{cm_id}/test", {}, status=422)
                self.assertEqual(hits, [])

    def test_browser_sandbox_env_isolation_and_malformed_report(self):
        if not shutil.which("bwrap") or not shutil.which("node"):
            self.skipTest("bwrap or node not available")
        harness = Path(self.enterContext(tempfile.TemporaryDirectory()))
        cli = harness / "node_modules/@playwright/test/cli.js"
        cli.parent.mkdir(parents=True)
        cli.write_text(
            "const fs = require('fs');\n"
            "console.log('DIAG_OUTPUT_MARKER');\n"
            "fs.writeFileSync(process.env.PLAYWRIGHT_JSON_OUTPUT_NAME, '{not-json');\n"
        )
        cfg = dict(
            SYNTHETICS_PLAYWRIGHT_DIR=str(harness),
            SYNTHETICS_BROWSER_SANDBOX="bwrap",
            SYNTHETICS_BROWSER_MODE="embedded",
        )
        with fresh(**cfg) as c:
            c.register()
            check = dict(
                name="EnvLeak",
                checkType="browser",
                intervalSeconds=3600,
                timeoutSeconds=20,
                failureThreshold=1,
                config=dict(
                    script="//",
                    env=dict(
                        LD_PRELOAD="/nonexistent_traceway_sentinel.so",
                        PLAYWRIGHT_JSON_OUTPUT_NAME="/tmp/evil_report.json",
                    ),
                ),
            )
            row = c.call("POST", "synthetics/checks", check, scoped=True, status=201)
            path = f"synthetics/checks/{row['id']}"
            c.call("POST", path + "/run", {}, scoped=True)
            deadline = time.time() + 20
            while not (rows := c.call("POST", path + "/results", PAGE, scoped=True)["data"]):
                self.assertLess(time.time(), deadline)
                time.sleep(0.2)
            msg = rows[0].get("errorMessage") or ""
            self.assertNotIn("cannot be preloaded", msg)
            self.assertNotIn("browser run failed to start", msg)
            self.assertIn("failed to parse", msg.lower())

    def test_dwarf_decompression_bomb_rejected(self):
        elf = make_bomb_elf(400 << 20)
        with fresh() as c:
            c.register(framework="flutter")
            sm_tok = c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]
            body, ctype = multipart({"arch": "x86_64"}, {"files": ("app.symbols", elf)})
            c.conn.request(
                "POST",
                "/api/symbols/upload",
                body,
                {"Authorization": "Bearer " + sm_tok, "Content-Type": ctype},
            )
            r = c.conn.getresponse()
            resp = r.read()
            self.assertEqual(r.status, 422)
            self.assertIn(b"maximum uncompressed size", resp)

    def test_mcp_oversized_batch_and_empty_promql(self):
        with fresh() as c:
            c.register()
            headers = {
                "Authorization": "Bearer " + c.token,
                "Content-Type": "application/json",
                "Accept": "application/json, text/event-stream",
            }
            c.conn.request(
                "POST",
                "/mcp",
                json.dumps(dict(
                    jsonrpc="2.0",
                    method="initialize",
                    params=dict(protocolVersion="2025-03-26", capabilities={}, clientInfo=dict(name="t", version="1")),
                    id=1,
                )),
                headers,
            )
            r = c.conn.getresponse()
            r.read()
            headers["Mcp-Session-Id"] = r.getheader("Mcp-Session-Id")
            batch = [dict(jsonrpc="2.0", method="ping", id=i) for i in range(1, 202)]
            c.conn.request("POST", "/mcp", json.dumps(batch), headers)
            r = c.conn.getresponse()
            r.read()
            self.assertEqual(r.status, 400)

            call = dict(
                jsonrpc="2.0",
                method="tools/call",
                id=2,
                params=dict(
                    name="query_metrics",
                    arguments=dict(
                        project_id=c.project,
                        queries=[dict(promql="", name="system.cpu.utilization", aggregation="avg")],
                    ),
                ),
            )
            c.conn.request("POST", "/mcp", json.dumps(call), headers)
            r = c.conn.getresponse()
            body = r.read().decode()
            self.assertNotIn('isError":true', body.replace(" ", ""))

    def test_promql_label_replace_capped(self):
        with fresh() as c:
            c.register()
            payload = dict(resourceMetrics=[dict(
                resource=dict(attributes=[dict(key="service.name", value=dict(stringValue="web"))]),
                scopeMetrics=[dict(metrics=[dict(
                    name="demo_metric",
                    gauge=dict(dataPoints=[dict(
                        timeUnixNano=str(AT * 10**9),
                        asDouble=1.0,
                        attributes=[dict(key="k", value=dict(stringValue="a" * 100))],
                    )]),
                )])],
            )])
            c.call("POST", "otel/v1/metrics", payload, token=c.ingest)
            expr = "demo_metric"
            for _ in range(4):
                expr = f'label_replace({expr}, "k", "$0$0$0$0$0$0$0$0$0$0", "k", "(.*)")'
            c.conn.request(
                "GET",
                f"/api/prometheus/{c.project}/api/v1/query?{urlencode(dict(query=expr, time=AT))}",
                headers={"Authorization": "Bearer " + c.token},
            )
            r = c.conn.getresponse()
            r.read()
            self.assertNotEqual(r.status, 200)

    def test_oauth_loopback_redirect_checks_query(self):
        with fresh() as c:
            c.register()
            reg = c.call(
                "POST",
                "oauth/register",
                dict(client_name="Local", redirect_uris=["http://127.0.0.1/callback"]),
                status=201,
                token="",
            )
            req = dict(
                client_id=reg["client_id"],
                redirect_uri="http://127.0.0.1:9999/callback?injected=1",
                code_challenge="a" * 43,
                code_challenge_method="S256",
                state="xyz",
                scope="traceway:read",
            )
            c.call("POST", "oauth/approve", req, status=400)

    def test_overview_traces_total_past_last_page(self):
        with fresh() as c:
            org_id = c.register()["organizations"][0]["id"]
            c.call("POST", "otel/v1/traces", dict(resourceSpans=[dict(
                resource=dict(attributes=[dict(key="service.name", value=dict(stringValue="web"))]),
                scopeSpans=[dict(spans=[dict(
                    traceId="1234567890abcdef1234567890abcdef", spanId="1234567890abcdef", name="GET /x", kind=2,
                    startTimeUnixNano=str(AT * 10**9), endTimeUnixNano=str((AT + 1) * 10**9), status={},
                )])],
            )]), token=c.ingest)
            p1 = c.call("POST", f"organizations/{org_id}/overview/traces",
                        dict(fromDate=iso(AT - 60), toDate=iso(AT + 60), scope="all", pagination=dict(page=1, pageSize=50)))
            p2 = c.call("POST", f"organizations/{org_id}/overview/traces",
                        dict(fromDate=iso(AT - 60), toDate=iso(AT + 60), scope="all", pagination=dict(page=50, pageSize=50)))
            self.assertEqual(p1["pagination"]["total"], 1)
            self.assertEqual(p2["pagination"]["total"], 1)

    def test_cli_regressions(self):
        cli_bin = os.environ.get("CLI")
        write_bin = os.environ.get("WRITE_CLI")
        if not cli_bin or not write_bin:
            self.skipTest("CLI and WRITE_CLI not set")

        with tempfile.TemporaryDirectory() as d:
            env_no_home = {k: v for k, v in os.environ.items() if k not in ("HOME", "XDG_CONFIG_HOME", "XDG_STATE_HOME")}
            p = subprocess.run([cli_bin, "profiles", "list"], cwd=d, env=env_no_home, capture_output=True, text=True)
            self.assertNotEqual(p.returncode, 0)

        with fresh() as c:
            bundle = c.register()
            org_id = bundle["organizations"][0]["id"]
            c.call("POST", "otel/v1/logs", issues.batch(), token=c.ingest)
            c.call("POST", "otel/v1/logs", make_logs(4), token=c.ingest)
            setup_tok = c.call("POST", "setup-tokens", dict(organizationId=org_id), status=201)["token"]
            with tempfile.TemporaryDirectory() as d:
                root = Path(d)
                env = dict(os.environ, XDG_CONFIG_HOME=str(root / "c"), XDG_STATE_HOME=str(root / "s"))
                cli_login(cli_bin, c.conn.port, env)

                # Uppercase 16-char hash
                p = subprocess.run(
                    [cli_bin, "exceptions", "show", issues.HASH.upper(), "--project", c.project, "-o", "json"],
                    text=True, capture_output=True, env=env,
                )
                self.assertEqual(p.returncode, 0, p.stderr)

                # LogQL matrix TTY output
                master, slave = pty.openpty()
                try:
                    proc = subprocess.Popen(
                        [cli_bin, "logs", "query", "--project", c.project, "--from", iso(AT - 60), "--to", iso(AT + 180),
                         "--logql", 'count_over_time({service="orders"}[1m])'],
                        stdin=slave, stdout=slave, stderr=slave, env=env,
                    )
                    os.close(slave)
                    chunks = []
                    while select.select([master], [], [], 3)[0]:
                        try:
                            data = os.read(master, 4096)
                            if not data:
                                break
                            chunks.append(data)
                        except OSError:
                            break
                    proc.wait(timeout=10)
                    out = b"".join(chunks).decode(errors="replace")
                finally:
                    os.close(master)
                self.assertEqual(proc.returncode, 0, out)
                self.assertIn("LABELS", out)

                # Setup apply rejects path traversal
                work = root / "app"
                work.mkdir()
                escaped = root / "escaped.env"
                bad_plan = work / "plan.json"
                bad_plan.write_text(json.dumps({
                    "url": f"http://127.0.0.1:{c.conn.port}",
                    "projects": [{
                        "name": REGISTRATION["projectName"],
                        "framework": REGISTRATION["framework"],
                        "envFile": "../escaped.env",
                        "envVar": "TRACEWAY_TOKEN",
                    }],
                }))
                p = subprocess.run(
                    [write_bin, "setup", "apply", "--plan", str(bad_plan), "--token", setup_tok],
                    capture_output=True, text=True, env=env,
                )
                self.assertNotEqual(p.returncode, 0)
                self.assertFalse(escaped.exists())


if __name__ == "__main__":
    unittest.main()
