"""Outbound HTTP through the proxy environment: SOCKS5, HTTP CONNECT, NO_PROXY and redirects,
for monitors and notification channels alike."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import select
import socket
from socketserver import StreamRequestHandler, ThreadingTCPServer
import ssl
import struct
import subprocess
import tempfile
import threading
import time
import unittest

from server import PAGE, fresh


class Target(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def answer(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length).decode() if length else ""
        if self.path == "/":
            # Local port scanners probe every new listener at /; no test uses that path.
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.server.seen.append(dict(method=self.command, path=self.path, host=self.headers.get("Host"),
                                     body=body, headers=[(k.lower(), v) for k, v in self.headers.items()]))
        status, location, payload = self.server.routes.get(self.path, (self.server.status, None, b"ok"))
        if isinstance(payload, str):
            payload = payload.encode()
        self.send_response(status)
        if location:
            self.send_header("Location", location)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    do_GET = do_POST = do_PUT = answer


def relay(a, b):
    with b:
        sockets = [a, b]
        while True:
            pending = a.pending() if hasattr(a, "pending") else 0
            ready = sockets if pending else select.select(sockets, [], [], 5)[0]
            if not ready:
                return
            for s in ready:
                data = s.recv(65536)
                if not data:
                    return
                (b if s is a else a).sendall(data)


class Socks(StreamRequestHandler):
    """RFC 1928 with username/password (RFC 1929); every destination is the local upstream."""
    rbufsize = 0

    def handle(self):
        read = lambda n: self.rfile.read(n)
        version, count = read(2)
        if version != 5:
            return
        methods = read(count)
        credentials = None
        if 2 in methods:
            self.wfile.write(b"\x05\x02")
            _, n = read(2)
            user = read(n).decode()
            n, = read(1)
            credentials = (user, read(n).decode())
            self.wfile.write(b"\x01\x00")
        else:
            self.wfile.write(b"\x05\x00")
        _, command, _, kind = read(4)
        if kind == 1:
            host = socket.inet_ntoa(read(4))
        elif kind == 3:
            n, = read(1)
            host = read(n).decode()
        else:
            host = socket.inet_ntop(socket.AF_INET6, read(16))
        port, = struct.unpack(">H", read(2))
        # A port scanner speaks HTTP to every new listener; only SOCKS5 greetings get here.
        self.server.log.append((command, kind, host, port, credentials))
        upstream = socket.create_connection(("127.0.0.1", self.server.upstream or port))
        self.wfile.write(b"\x05\x00\x00\x01" + socket.inet_aton("127.0.0.1") + struct.pack(">H", 0))
        relay(self.request, upstream)


class Forward(StreamRequestHandler):
    """An HTTP proxy for CONNECT and absolute-form requests; every destination is the local upstream."""
    rbufsize = 0

    def handle(self):
        head = b""
        while not head.endswith(b"\r\n\r\n"):
            byte = self.rfile.read(1)
            if not byte:
                return
            head += byte
        line = head.decode().split("\r\n")[0]
        method, target, _ = line.split(" ")
        if method != "CONNECT" and not target.startswith("http://"):
            self.wfile.write(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
            return
        self.server.log.append(line)
        authority = target if method == "CONNECT" else target.split("/")[2]
        port = int(authority.rsplit(":", 1)[1]) if ":" in authority else 80
        upstream = socket.create_connection(("127.0.0.1", self.server.upstream or port))
        if method == "CONNECT":
            self.wfile.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
        else:
            upstream.sendall(head)
        relay(self.request, upstream)


def without_resolver(error):
    """Go names the DNS server it asked, but only where it does not use the C library's resolver."""
    return re.sub(r" on \S+:53(?=: no such host)", "", error)


class Egress(unittest.TestCase):
    def serve(self, server):
        server.daemon_threads = True
        self.enterContext(server)
        threading.Thread(target=server.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(server.shutdown)
        server.port = server.server_address[1]
        return server

    def target(self, tls=None, status=200):
        server = ThreadingHTTPServer(("127.0.0.1", 0), Target)
        server.seen, server.routes, server.status = [], {}, status
        if tls:
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        return self.serve(server)

    def proxy(self, handler, upstream=None):
        server = ThreadingTCPServer(("127.0.0.1", 0), handler)
        server.log, server.upstream = [], upstream
        return self.serve(server)

    def certificate(self, *names):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        run = lambda *args: subprocess.run(["openssl", *args], stderr=subprocess.DEVNULL, check=True)
        root, key, cert = folder/"root", folder/"key", folder/"cert"
        run("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "10", "-subj", "/CN=Lab",
            "-keyout", folder/"rootkey", "-out", root)
        run("req", "-newkey", "rsa:2048", "-nodes", "-subj", f"/CN={names[0]}", "-keyout", key, "-out", folder/"csr")
        (folder/"ext").write_text("subjectAltName=" + ",".join(f"DNS:{n}" for n in names) + "\nbasicConstraints=CA:FALSE\n")
        run("x509", "-req", "-in", folder/"csr", "-CA", root, "-CAkey", folder/"rootkey", "-CAcreateserial",
            "-days", "10", "-extfile", folder/"ext", "-out", cert)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        return root, context

    def start(self, **settings):
        self.c = self.enterContext(fresh(**settings))
        self.c.register()

    def channel(self, kind, config):
        channel = self.c.call("POST", "notification-channels", dict(name=kind, channelType=kind, config=config),
                              scoped=True, status=201)
        return channel["id"]

    def notify(self, kind, config, status=200):
        id = self.channel(kind, config)
        return self.c.call("POST", f"notification-channels/{id}/test", {}, scoped=True, status=status)

    def probe(self, config, timeout=5, kind="http"):
        body = dict(name="Egress", checkType=kind, intervalSeconds=3600, timeoutSeconds=timeout,
                    failureThreshold=1, config=config)
        path = f"synthetics/checks/{self.c.call('POST', 'synthetics/checks', body, scoped=True, status=201)['id']}"
        self.c.call("POST", path+"/run", {}, scoped=True)
        for _ in range(500):
            rows = self.c.call("POST", path+"/results", PAGE, scoped=True)["data"]
            if rows:
                return rows[0]
            time.sleep(.02)
        self.fail("no result")

    def test_socks(self):
        site = self.target()
        root, tls = self.certificate("secure.test")
        secure = self.target(tls)
        plain = self.proxy(Socks)
        encrypted = self.proxy(Socks, upstream=secure.port)
        self.start(HTTP_PROXY=f"socks5://user:p%40ss@127.0.0.1:{plain.port}",
                   HTTPS_PROXY=f"socks5h://127.0.0.1:{encrypted.port}", SSL_CERT_FILE=str(root))
        self.notify("webhook", dict(url=f"http://hook.test:{site.port}/w"))
        self.assertEqual(plain.log, [(1, 3, "hook.test", site.port, ("user", "p@ss"))])
        self.assertEqual([(s["method"], s["path"], s["host"]) for s in site.seen],
                         [("POST", "/w", f"hook.test:{site.port}")])
        plain.log.clear()
        result = self.probe(dict(url=f"http://site.test:{site.port}/p"))
        self.assertEqual(result["status"], "up", result)
        result = self.probe(dict(url=f"http://site.test:{site.port}/h", headers={"Host": "status.example.com"}))
        self.assertEqual(result["status"], "up", result)
        self.assertEqual(plain.log, [(1, 3, "site.test", site.port, ("user", "p@ss"))] * 2)
        self.assertEqual([(s["path"], s["host"]) for s in site.seen[1:]],
                         [("/p", f"site.test:{site.port}"), ("/h", "status.example.com")])
        result = self.probe(dict(url="https://secure.test/s"))
        self.assertEqual((result["status"], result["statusCode"]), ("up", 200), result)
        self.notify("webhook", dict(url="https://secure.test/w"))
        self.assertEqual(encrypted.log, [(1, 3, "secure.test", 443, None)] * 2)
        self.assertEqual([s["path"] for s in secure.seen], ["/s", "/w"])
        result = self.probe(dict(url=f"http://127.0.0.1:{site.port}/loopback"))
        self.assertEqual(result["status"], "up", result)
        self.assertEqual(len(plain.log), 2)

    def test_https_proxy(self):
        root, tls = self.certificate("api.telegram.org", "api.github.com", "hooks.slack.com", "hook.example")
        service = self.target(tls)
        service.routes = {"/bot1:fake/sendMessage": (200, None, '{"ok":true}'),
                          "/repos/o/r/issues": (201, None, "{}")}
        proxy = self.proxy(Forward, upstream=service.port)
        self.start(HTTPS_PROXY=f"127.0.0.1:{proxy.port}", SSL_CERT_FILE=str(root))
        self.notify("telegram", dict(botToken="1:fake", chatId="42"))
        self.notify("github", dict(owner="o", repo="r", token="ghp_fake"))
        self.notify("slack", dict(webhookUrl="https://hooks.slack.com/services/T/B/x"))
        self.notify("webhook", dict(url="https://hook.example/w"))
        self.assertEqual(proxy.log, [f"CONNECT {host}:443 HTTP/1.1" for host in
                                     ["api.telegram.org", "api.github.com", "hooks.slack.com", "hook.example"]])
        self.assertEqual([(s["method"], s["path"]) for s in service.seen],
                         [("POST", "/bot1:fake/sendMessage"), ("POST", "/repos/o/r/issues"),
                          ("POST", "/services/T/B/x"), ("POST", "/w")])

    def test_no_proxy(self):
        site = self.target()
        proxy = self.proxy(Forward, upstream=site.port)
        self.start(HTTP_PROXY=f"http://127.0.0.1:{proxy.port}",
                   NO_PROXY=" skip.test,.sub.test,*.star.test,port.test:81,UPPER.TEST,:9")
        routed = {}
        for host in ["skip.test", "a.skip.test", "noskip.test", "sub.test", "x.sub.test", "star.test",
                     "y.star.test", "port.test", "port.test:81", "upper.test", "other.test:9"]:
            proxy.log.clear()
            id = self.channel("webhook", dict(url=f"http://{host}/n"))
            try:
                self.c.call("POST", f"notification-channels/{id}/test", {}, scoped=True)
                delivered = True
            except AssertionError as e:
                self.assertIn("expected 200, got 422", str(e))
                delivered = False
            routed[host] = bool(proxy.log)
            self.assertEqual(delivered, routed[host], host)
        self.assertEqual(routed, {"skip.test": False, "a.skip.test": False, "noskip.test": True, "sub.test": True,
                                  "x.sub.test": False, "star.test": True, "y.star.test": False, "port.test": True,
                                  "port.test:81": False, "upper.test": False, "other.test:9": True})

    def test_delivery_errors(self):
        """A failed delivery names Go's transport error, without the URL that holds the credential."""
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            closed = s.getsockname()[1]
        self.start()
        failed = "Test notification failed: "
        self.assertEqual(without_resolver(self.notify("webhook", dict(url="http://nowhere.test/w"), 422)["error"]),
                         failed+"webhook request failed: dial tcp: lookup nowhere.test: no such host")
        self.assertEqual(self.notify("webhook", dict(url=f"http://127.0.0.1:{closed}/w?token=secret"), 422),
                         {"error": failed+f"webhook request failed: dial tcp 127.0.0.1:{closed}: connect: "
                                          "connection refused"})
        url = f"http://127.0.0.1:{closed}/services/T/B/x"
        self.assertEqual(self.notify("slack", dict(webhookUrl=url), 422),
                         {"error": failed+f"Slack request failed: dial tcp 127.0.0.1:{closed}: connect: "
                                          "connection refused"})

    def test_host_of_the_url(self):
        site = self.target()
        proxy = self.proxy(Forward)
        self.start(HTTP_PROXY=f"http://127.0.0.1:{proxy.port}")
        for host in [f"site.test:{site.port}", "status.example.com"]:
            result = self.probe(dict(url=f"http://site.test:{site.port}/same", headers={"Host": host}))
            self.assertEqual(result["status"], "up", result)
        self.assertEqual(proxy.log, [f"GET http://site.test:{site.port}/same HTTP/1.1",
                                     f"CONNECT site.test:{site.port} HTTP/1.1"])
        self.assertEqual([s["host"] for s in site.seen], [f"site.test:{site.port}", "status.example.com"])

    def test_odd_scheme_proxy(self):
        site = self.target()
        proxy = self.proxy(Forward, upstream=site.port)
        self.start(HTTP_PROXY=f"ftp://127.0.0.1:{proxy.port}")
        self.notify("webhook", dict(url="http://hook.test/odd"))
        result = self.probe(dict(url="http://site.test/odd"))
        self.assertEqual(result["status"], "up", result)
        self.assertEqual(proxy.log, ["POST http://hook.test/odd HTTP/1.1", "GET http://site.test/odd HTTP/1.1"])

    def test_probe_errors(self):
        def listen(handler, tls=None):
            server = socket.create_server(("127.0.0.1", 0))
            self.enterContext(server)
            def loop():
                while True:
                    try:
                        conn, _ = server.accept()
                        if tls:
                            conn = tls.wrap_socket(conn, server_side=True)
                        threading.Thread(target=handler, args=(conn,), daemon=True).start()
                    except OSError:
                        if server.fileno() < 0:
                            return
            threading.Thread(target=loop, daemon=True).start()
            return server.getsockname()[1]
        def head(conn):
            data = b""
            try:
                while b"\r\n\r\n" not in data and (chunk := conn.recv(4096)):
                    data += chunk
            except OSError:
                pass
        def silent(conn):
            head(conn)
            time.sleep(5)
        def close(conn):
            head(conn)
            conn.close()
        def short(conn):
            head(conn)
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nabc")
            conn.close()
        def ok(conn):
            head(conn)
            try:
                conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
            except OSError:
                pass
            conn.close()
        def tls(*names, ip=None):
            folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
            sans = ",".join([f"DNS:{n}" for n in names] + ([f"IP:{ip}"] if ip else []))
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "10", "-subj", "/CN=leaf",
                            "-addext", "subjectAltName=" + sans, "-addext", "basicConstraints=critical,CA:FALSE",
                            "-keyout", folder/"key", "-out", folder/"cert"], stderr=subprocess.DEVNULL, check=True)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(folder/"cert", folder/"key")
            return context
        self.start()
        cases = [
            ("http://nothing.invalid/x", "dial tcp: lookup nothing.invalid: no such host"),
            ("http://127.0.0.1:1/x", "dial tcp 127.0.0.1:1: connect: connection refused"),
            (f"http://127.0.0.1:{listen(silent)}/x", "context deadline exceeded"),
            (f"http://127.0.0.1:{listen(close)}/x", "EOF"),
            (f"https://localhost:{listen(ok, tls('localhost'))}/x",
             "tls: failed to verify certificate: x509: certificate signed by unknown authority"),
            (f"https://127.0.0.1:{listen(ok, tls('localhost'))}/x",
             "tls: failed to verify certificate: x509: cannot validate certificate for 127.0.0.1 because it doesn't contain any IP SANs"),
            (f"https://127.0.0.1:{listen(ok, tls('a.test', ip='10.1.2.3'))}/x",
             "tls: failed to verify certificate: x509: certificate is valid for 10.1.2.3, not 127.0.0.1"),
            (f"https://localhost:{listen(ok, tls('other.test', 'b.test'))}/x",
             "tls: failed to verify certificate: x509: certificate is valid for other.test, b.test, not localhost"),
        ]
        for url, cause in cases:
            with self.subTest(url=url):
                result = self.probe(dict(url=url), timeout=2)
                self.assertEqual(without_resolver(result["errorMessage"]), f'Get "{url}": {cause}')
        result = self.probe(dict(url=f"http://127.0.0.1:{listen(short)}/x"), timeout=2)
        self.assertEqual(result["errorMessage"], "failed to read response body: unexpected EOF")

    def test_tcp_failures(self):
        self.start()
        for host, cause in [("127.0.0.1", "dial tcp 127.0.0.1:1: connect: connection refused"),
                            ("nothing.invalid", "dial tcp: lookup nothing.invalid: no such host")]:
            with self.subTest(host=host):
                result = self.probe(dict(host=host, port=1), kind="tcp")
                self.assertEqual(without_resolver(result["errorMessage"]), cause)

    def test_headers(self):
        site = self.target()
        self.start()
        url = f"http://127.0.0.1:{site.port}/h"
        wanted = ["authorization", "connection", "content-type", "referer", "user-agent", "x-a", "x-traceway-synthetics"]
        for config in [dict(headers={"Authorization": "Token a", "x-a": "1", "Referer": "http://ref.example/"},
                            auth=dict(type="bearer", token="t"), body="x", bodyContentType="text/plain"),
                       dict(headers={"User-Agent": "Mine", "Content-Type": "application/json", "X-Traceway-Synthetics": "0"},
                            auth=dict(type="basic", username="u", password="p"), body="{}", bodyContentType="text/plain"),
                       dict(headers={"User-Agent": "", " ": "skipped"}, body="", bodyContentType="text/plain",
                            auth=dict(type="header", headerName="X-A", headerValue="2"))]:
            result = self.probe(dict(config, url=url, method="POST"))
            self.assertEqual(result["status"], "up", result)
        self.assertEqual([sorted((k, v) for k, v in s["headers"] if k in wanted) for s in site.seen], [
            [("authorization", "Bearer t"), ("connection", "close"), ("content-type", "text/plain"),
             ("referer", "http://ref.example/"), ("user-agent", "Traceway-Synthetics/1.0"), ("x-a", "1"),
             ("x-traceway-synthetics", "1")],
            [("authorization", "Basic dTpw"), ("connection", "close"), ("content-type", "application/json"),
             ("user-agent", "Mine"), ("x-traceway-synthetics", "1")],
            [("connection", "close"), ("user-agent", "Traceway-Synthetics/1.0"), ("x-a", "2"), ("x-traceway-synthetics", "1")]])
        self.assertEqual([s["body"] for s in site.seen], ["x", "{}", ""])
        site.seen.clear()
        self.notify("webhook", dict(url=url))
        self.notify("slack", dict(webhookUrl=url))
        self.assertEqual([dict(s["headers"])["user-agent"] for s in site.seen], ["Go-http-client/1.1"] * 2)

    def test_redirects(self):
        site = self.target()
        self.start()
        base = f"http://127.0.0.1:{site.port}"
        site.routes = {"/found": (302, "/landed", b""), "/temporary": (307, "/kept", b""),
                       "/put": (301, "/moved", b"")}
        self.notify("slack", dict(webhookUrl=base+"/found"))
        self.notify("slack", dict(webhookUrl=base+"/temporary"))
        self.assertEqual([(s["method"], s["path"], bool(s["body"])) for s in site.seen],
                         [("POST", "/found", True), ("GET", "/landed", False),
                          ("POST", "/temporary", True), ("POST", "/kept", True)])
        site.seen.clear()
        for host in [None, "status.example.com"]:
            headers = {"Host": host} if host else {}
            result = self.probe(dict(url=base+"/put", method="PUT", body="x", followRedirects=True, headers=headers))
            self.assertEqual((result["status"], result["statusCode"]), ("up", 200), result)
        self.assertEqual([(s["method"], s["path"], s["body"]) for s in site.seen],
                         [("PUT", "/put", "x"), ("GET", "/moved", "")] * 2)
        site.routes = {f"/r{i}": (302, f"/r{i+1}", b"") for i in range(12)}
        for host in [None, "status.example.com"]:
            site.seen.clear()
            headers = {"Host": host} if host else {}
            result = self.probe(dict(url=base+"/r0", followRedirects=True, headers=headers))
            self.assertEqual((result["status"], result["errorMessage"]), ("down", 'Get "/r10": stopped after 10 redirects'))
            self.assertEqual(len(site.seen), 10)
        site.routes = {"/scheme": (302, "ftp://files.test/x", b"")}
        result = self.probe(dict(url=base+"/scheme", method="POST", followRedirects=True))
        self.assertEqual(result["errorMessage"], 'Post "ftp://files.test/x": unsupported protocol scheme "ftp"')


if __name__ == "__main__":
    unittest.main()
