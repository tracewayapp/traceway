"""A Host entry in an HTTP monitor: save-time checks and the Host each request carries."""
import base64
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import select
import socket
from socketserver import StreamRequestHandler, ThreadingTCPServer
import sqlite3
import ssl
import subprocess
import tempfile
import threading
import time
import unittest

from server import PAGE, fresh

INVALID = "The Host header must contain a hostname or IP address and an optional port."
ONCE = "Specify Host only once in the request headers."


class Target(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.server.seen.append(dict(path=self.path, host=self.headers.get("Host"),
                                     custom=self.headers.get("X-Custom"),
                                     auth=self.headers.get("Authorization")))
        location = self.server.routes.get(self.path.rsplit("?", 1)[0])
        self.send_response(302 if location else 200)
        if location:
            self.send_header("Location", location.replace("{port}", str(self.server.port)))
        self.send_header("Content-Length", "0")
        self.end_headers()


class Proxy(StreamRequestHandler):
    rbufsize = 0

    def handle(self):
        if hasattr(self.request, "selected_alpn_protocol"):
            self.server.alpn.append(self.request.selected_alpn_protocol())
        head = b""
        while not head.endswith(b"\r\n\r\n"):
            byte = self.rfile.read(1)
            if not byte:
                return
            head += byte
        line, *fields = head.decode().split("\r\n")
        headers = {k.lower(): v.strip() for k, _, v in (f.partition(":") for f in fields if f)}
        method, target, _ = line.split(" ")
        if method != "CONNECT" and not target.startswith("http://"):
            # Local port scanners probe new listeners with origin-form requests; a proxy refuses them.
            self.wfile.write(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
            return
        self.server.log.append((line, headers.get("proxy-authorization")))
        if method == "CONNECT":
            if self.server.reject:
                self.wfile.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
                return
            upstream = socket.create_connection(("127.0.0.1", int(target.rsplit(":", 1)[1])))
            self.wfile.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
        else:
            port = int(target.split("/")[2].rsplit(":", 1)[1])
            upstream = socket.create_connection(("127.0.0.1", port))
            upstream.sendall(head)
        self.wfile.flush()
        with upstream:
            sockets = [self.request, upstream]
            while True:
                pending = self.request.pending() if hasattr(self.request, "pending") else 0
                ready = sockets if pending else select.select(sockets, [], [], 5)[0]
                if not ready:
                    return
                for s in ready:
                    data = s.recv(65536)
                    if not data:
                        return
                    (upstream if s is self.request else self.request).sendall(data)


class MonitorHost(unittest.TestCase):
    def start(self, **settings):
        self.c = self.enterContext(fresh(**settings))
        self.c.register()

    def certificate(self):
        if not hasattr(self, "cert"):
            folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
            self.key, self.cert = folder/"key", folder/"cert"
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "10",
                            "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
                            "-keyout", self.key, "-out", self.cert], stderr=subprocess.DEVNULL, check=True)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(self.cert, self.key)
        return context

    def serve(self, server):
        server.daemon_threads = True
        self.enterContext(server)
        threading.Thread(target=server.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(server.shutdown)
        server.port = server.server_address[1]
        return server

    def target(self, routes=None, tls=None):
        server = ThreadingHTTPServer(("127.0.0.1", 0), Target)
        server.seen, server.routes = [], routes or {}
        if tls:
            server.sni = []
            tls.sni_callback = lambda sock, name, ctx: server.sni.append(name)
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        return self.serve(server)

    def proxy(self, tls=None):
        server = ThreadingTCPServer(("127.0.0.1", 0), Proxy)
        server.log, server.alpn, server.reject = [], [], False
        if tls:
            tls.set_alpn_protocols(["http/1.1"])
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        return self.serve(server)

    def body(self, config, **fields):
        return {**dict(name="Host", checkType="http", intervalSeconds=3600, timeoutSeconds=3,
                       failureThreshold=1, config=config), **fields}

    def create(self, config, status=201, **fields):
        return self.c.call("POST", "synthetics/checks", self.body(config, **fields), scoped=True, status=status)

    def update(self, id, config=None, status=200, **fields):
        body = self.body(config, **fields)
        if config is None:
            del body["config"]
        return self.c.call("PUT", f"synthetics/checks/{id}", body, scoped=True, status=status)

    def execute(self, id):
        path = f"synthetics/checks/{id}"
        self.c.call("POST", path+"/run", {}, scoped=True)
        for _ in range(400):
            rows = self.c.call("POST", path+"/results", PAGE, scoped=True)["data"]
            if rows:
                return rows[0]
            time.sleep(.02)
        self.fail("no result")

    def probe(self, config):
        return self.execute(self.create(config)["id"])

    def test_save(self):
        self.start()
        url = "http://127.0.0.1:9/"
        for config, message in [
            (dict(url="", headers={"Host": "one.example", "host": "two.example"}), ONCE),
            (dict(url=url, headers={"Host": "one.example", "host": "two.example"},
                  auth=dict(type="header", headerName="Host", headerValue="three.example")), ONCE),
            (dict(url="", headers={"Host": "not a host"}), INVALID),
            (dict(url=url, auth=dict(type="header", headerName="HOST", headerValue="https://wrong.example/")), INVALID),
        ] + [(dict(url=url, headers={"hOST": value}), INVALID) for value in [
            "", " ", "not a host", "bad.example]", "　", "<status.example.com>", '"status.example.com"',
            "status.example.com\r\n", "a:1:2", "status.example.com:port", "[192.0.2.1]", "[::1", "x[::1]",
            "user@status.example.com", "status.example.com/path", "status%2Eexample.com", "-bücher.example"]]:
            with self.subTest(config=config):
                self.assertEqual(self.create(config, 422)["error"], message)
        for headers, auth in [
            ({"hOsT": " status.example.com:8443\t"}, {}), ({"Host": "[2001:db8::1]:8080"}, {}),
            ({"Host": "BÜCHER.example:8080"}, {}), ({"Host": "status.example.com:"}, {}),
            ({"Host": "<invalid>"}, dict(type="header", headerName="host", headerValue="status.example.com")),
            ({"Host ": "ignored"}, {}), ({"Host": "bad host"}, dict(type="header", headerName="Host"))]:
            with self.subTest(headers=headers, auth=auth):
                if headers.get("Host") == "bad host":
                    auth["headerValue"] = "ok.example"
                self.create(dict(url=url, headers=headers, auth=auth))

    def test_older_monitor(self):
        self.start()
        target = self.target()
        url = f"http://127.0.0.1:{target.port}/"
        id = self.create(dict(url=url), enabled=False)["id"]
        saved = dict(url=url, headers={"Host": "bad host"})
        with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db, db:
            db.execute("UPDATE synthetic_checks SET config=?,enabled=1,next_run_at='2999-01-01T00:00:00Z' WHERE id=?",
                       (json.dumps(saved), id))
        self.assertEqual(self.update(id, name="Renamed")["name"], "Renamed")
        same = dict(headers={"Host": "bad host"}, method="", auth=None, url=url)
        self.update(id, same)
        result = self.execute(id)
        self.assertEqual((result["status"], result["errorMessage"]), ("down", INVALID))
        self.assertEqual(target.seen, [])
        self.assertFalse(self.update(id, enabled=False)["enabled"])
        self.assertEqual(self.update(id, status=422, enabled=True)["error"], INVALID)
        self.assertEqual(self.update(id, dict(saved, method="GET"), 422, enabled=False)["error"], INVALID)
        self.assertEqual(self.update(id, dict(saved, followRedirects=True), 422, enabled=False)["error"], INVALID)
        self.update(id, enabled=False, intervalSeconds=60)
        self.assertTrue(self.update(id, dict(url=url), enabled=True)["enabled"])

    def test_direct(self):
        self.start()
        target = self.target()
        port = target.port
        for i, (config, host) in enumerate([
            (dict(headers={"Host": "status.example.com"}), "status.example.com"),
            (dict(headers={"host": "status.example.com"}), "status.example.com"),
            (dict(auth=dict(type="header", headerName="Host", headerValue="status.example.com")), "status.example.com"),
            (dict(headers={"hOsT": " status.example.com:8443\t"}), "status.example.com:8443"),
            (dict(headers={"Host": "default.example.com"},
                  auth=dict(type="header", headerName="HOST", headerValue=" status.example.com ")), "status.example.com"),
            (dict(headers={"Host": "[2001:db8::1]:8080"}), "[2001:db8::1]:8080"),
            (dict(headers={"Host": "BÜCHER.example:8080"}), "xn--bcher-kva.example:8080"),
            (dict(headers={"Host": "shop.example", "X-Custom": "value"}, auth=dict(type="bearer", token="monitor")),
             "shop.example"),
            (dict(headers={}), f"127.0.0.1:{port}"),
        ]):
            with self.subTest(config=config):
                result = self.probe(dict(config, url=f"http://127.0.0.1:{port}/d{i}"))
                self.assertEqual(result["status"], "up", result)
                seen = [s for s in target.seen if s["path"] == f"/d{i}"]
                self.assertEqual({s["host"] for s in seen}, {host})
        last = [s for s in target.seen if s["path"] == "/d7"][0]
        self.assertEqual((last["custom"], last["auth"]), ("value", "Bearer monitor"))

    def test_redirects(self):
        self.start()
        other = self.target({"/end": "http://127.0.0.1:{origin}/back"})
        origin = self.target({"/": "/next", "/next": "http://127.0.0.1:{port}/abs",
                              "/abs": f"//127.0.0.1:{other.port}/end"})
        other.routes["/end"] = f"http://127.0.0.1:{origin.port}/back"
        result = self.probe(dict(url=f"http://127.0.0.1:{origin.port}/", followRedirects=True,
                                 headers={"Host": "status.example.com"}))
        self.assertEqual((result["status"], result["statusCode"]), ("up", 200), result)
        self.assertEqual([(s["path"], s["host"]) for s in origin.seen],
                         [(p, "status.example.com") for p in ["/", "/next", "/abs", "/back"]])
        self.assertEqual([(s["path"], s["host"]) for s in other.seen], [("/end", f"127.0.0.1:{other.port}")])
        origin.seen.clear()
        result = self.probe(dict(url=f"http://127.0.0.1:{origin.port}/", headers={"Host": "status.example.com"}))
        self.assertEqual((result["status"], result["statusCode"]), ("up", 302), result)
        self.assertEqual([(s["path"], s["host"]) for s in origin.seen], [("/", "status.example.com")])

    def test_tls(self):
        self.start()
        target = self.target(tls=self.certificate())
        result = self.probe(dict(url=f"https://localhost:{target.port}/", skipTlsVerify=True,
                                 headers={"Host": "shop.example"}))
        self.assertEqual(result["status"], "up", result)
        self.assertEqual(([s["host"] for s in target.seen], set(target.sni)), (["shop.example"], {"localhost"}))

    def test_forward_proxy(self):
        proxy = self.proxy()
        self.start(HTTP_PROXY=f"user:p%40ss@127.0.0.1:{proxy.port}")
        target = self.target()
        site = f"site.test:{target.port}"
        credentials = "Basic " + base64.b64encode(b"user:p@ss").decode()
        result = self.probe(dict(url=f"http://{site}/tunnel", headers={"Host": "status.example.com"}))
        self.assertEqual(result["status"], "up", result)
        self.assertEqual(proxy.log, [(f"CONNECT {site} HTTP/1.1", credentials)])
        self.assertEqual([(s["path"], s["host"]) for s in target.seen], [("/tunnel", "status.example.com")])
        proxy.log.clear()
        result = self.probe(dict(url=f"http://{site}/plain"))
        self.assertEqual(result["status"], "up", result)
        self.assertEqual(proxy.log, [(f"GET http://{site}/plain HTTP/1.1", credentials)])
        self.assertEqual(target.seen[-1]["host"], site)
        proxy.reject = True
        result = self.probe(dict(url=f"http://{site}/rejected", headers={"Host": "status.example.com"}))
        self.assertEqual((result["status"], result["errorMessage"]), ("down",
            f'Get "http://{site}/rejected": proxy rejected CONNECT to {site} for the custom Host header (HTTP 403)'))

    def test_odd_proxy_credentials(self):
        """A proxy value url.Parse reads with an escape it refuses: "user:..." parses as a URL of
        scheme user and no host, which Go keeps; one it cannot parse at all is ignored."""
        for credentials in ["user:p%+fss", "user:p%zzss"]:
            proxy = self.proxy()
            self.start(HTTP_PROXY=f"{credentials}@127.0.0.1:{proxy.port}")
            site = f"site.test:{self.target().port}"
            result = self.probe(dict(url=f"http://{site}/tunnel", headers={"Host": "status.example.com"}))
            self.assertEqual((result["status"], result["errorMessage"]), ("down",
                f'Get "http://{site}/tunnel": unsupported proxy scheme "user" for a custom Host header'))
            result = self.probe(dict(url=f"http://{site}/plain"))
            self.assertEqual((result["status"], result["errorMessage"]), ("down",
                f'Get "http://{site}/plain": proxyconnect tcp: dial tcp :0: connect: connection refused'))
            self.assertEqual(proxy.log, [])
        proxy = self.proxy()
        self.start(HTTP_PROXY=f"us%+fer:x@127.0.0.1:{proxy.port}")
        site = f"site.test:{self.target().port}"
        for config in [dict(url=f"http://{site}/tunnel", headers={"Host": "status.example.com"}),
                       dict(url=f"http://{site}/plain")]:
            self.assertEqual(self.probe(config)["status"], "down")
        self.assertEqual(proxy.log, [])

    def test_tls_proxy(self):
        proxy = self.proxy(self.certificate())
        target = self.target()
        site = f"site.test:{target.port}"
        config = dict(url=f"http://{site}/", headers={"Host": "status.example.com"})
        self.start(HTTP_PROXY=f"https://localhost:{proxy.port}", SSL_CERT_FILE=str(self.cert))
        result = self.probe(config)
        self.assertEqual(result["status"], "up", result)
        self.assertEqual((proxy.log, proxy.alpn), ([(f"CONNECT {site} HTTP/1.1", None)], ["http/1.1"]))
        self.assertEqual(target.seen[-1]["host"], "status.example.com")
        self.start(HTTP_PROXY=f"https://localhost:{proxy.port}")
        result = self.probe(config)
        self.assertEqual(result["status"], "down", result)
        self.assertIn("dial proxy", result["errorMessage"])
        result = self.probe(dict(config, skipTlsVerify=True))
        self.assertEqual(result["status"], "up", result)


if __name__ == "__main__":
    unittest.main()
