"""HTTP/1.x as Go's net/http serves it, checked on raw sockets: request targets, HEAD, framing,
connection reuse and the replies the server writes itself."""
import gzip
import json
import re
import socket
import threading
import time
import unittest

from server import fresh

BAD = b"HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n400 Bad Request"


def exchange(port, data, idle=0.4, total=5.0, half=False):
    """Sends `data` and returns what came back before the server went quiet, and whether it closed.
    `half` ends the upload after `data`."""
    s = socket.create_connection(("127.0.0.1", port))
    s.settimeout(idle)

    def send():
        try:
            s.sendall(data)
            if half:
                s.shutdown(socket.SHUT_WR)
        except OSError:
            pass
    threading.Thread(target=send, daemon=True).start()
    out, closed, end = b"", False, time.time() + total
    while time.time() < end:
        try:
            chunk = s.recv(1 << 16)
        except socket.timeout:
            break
        except ConnectionResetError:
            closed = True
            break
        if not chunk:
            closed = True
            break
        out += chunk
    s.close()
    return re.sub(rb"\r\nDate: [^\r]+", b"\r\nDate: X", out), closed


def get(target, method=b"GET", headers=b"", proto=b"HTTP/1.1"):
    return method + b" " + target + b" " + proto + b"\r\nHost: x\r\n" + headers + b"\r\n"


def head_of(raw):
    head, _, body = raw.partition(b"\r\n\r\n")
    lines = head.split(b"\r\n")
    return lines[0], [tuple(line.split(b": ", 1)) for line in lines[1:]], body


def dechunk(body):
    out = b""
    while True:
        size, _, rest = body.partition(b"\r\n")
        n = int(size, 16)
        if n == 0:
            return out
        out, body = out + rest[:n], rest[n + 2:]


SECURITY = [(b"Content-Security-Policy", b"frame-ancestors 'none'; base-uri 'self'; form-action 'self'"),
            (b"Referrer-Policy", b"strict-origin-when-cross-origin"), (b"Vary", b"Accept-Encoding"),
            (b"X-Content-Type-Options", b"nosniff"), (b"X-Frame-Options", b"DENY")]
JSON = (b"Content-Type", b"application/json; charset=utf-8")
NOT_FOUND = [SECURITY[0], JSON] + SECURITY[1:] + [(b"Date", b"X"), (b"Content-Length", b"21")]


class Http1(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = fresh()
        cls.c = cls.server.__enter__()
        cls.c.register()
        cls.port = cls.c.conn.port

    @classmethod
    def tearDownClass(cls):
        cls.server.__exit__(None, None, None)

    def send(self, data, **kw):
        return exchange(self.port, data, **kw)

    def test_target_bytes(self):
        """Every byte, raw in the path and in the query, on a route with a parameter, a route
        that reads the query, the app shell and a static file."""
        auth = b"Authorization: Bearer " + self.c.token.encode() + b"\r\n"
        for b in range(256):
            c = bytes([b])
            bad = b < 0x20 or b in (0x20, 0x7f)
            cases = [
                (b"/api/dashboards/a" + c + b"b", b"bad" if bad or c == b"%" else b"404" if c == b"/" else b"400"),
                (b"/api/has-organizations?v" + c + b"w", b"bad" if bad else b"200"),
                (b"/spa" + c + b"z", b"bad" if bad or c == b"%" else b"200"),
                (b"/_app/version.json" + c + b"z",
                 b"bad" if bad or c == b"%" else b"200" if c == b"?" else b"404"),
            ]
            for target, status in cases:
                with self.subTest(target=target):
                    raw, closed = self.send(get(target, headers=auth), idle=0.3)
                    if status == b"bad":
                        self.assertEqual((raw, closed), (BAD, True))
                    else:
                        self.assertEqual(raw.split(b" ")[1], status, raw[:200])
                        self.assertFalse(closed)

    def test_target_forms(self):
        for target, status in [
            (b"/api/has-organization%73", b"200"), (b"/%61pi/has-organizations", b"200"),
            (b"/api/password-reset/a%2Fb", b"404"), (b"/api/password-reset/%E2%82%AC", b"200"),
            (b"/api/password-reset/\xe2\x82\xac", b"200"), (b"/api/password-reset/\xff\xfe", b"200"),
            (b"/api/password-reset/a%bb", b"200"), (b"/api/password-reset/%zz", b"400"), (b"/a%", b"400"),
            (b"//api/has-organizations", b"200"), (b"/./api/has-organizations", b"200"),
            (b"/../api/has-organizations", b"200"), (b"/api/../api/has-organizations", b"404"),
            (b"http://x/api/has-organizations", b"200"), (b"*", b"200"), (b"api/has-organizations", b"400"),
            (b"/api/has-organizations#frag", b"404"), (b"/_app/%76ersion.json", b"200"),
            (b"/" + b"a" * 100000, b"200"),
        ]:
            with self.subTest(target=target[:60]):
                raw, _ = self.send(get(target))
                self.assertEqual(raw.split(b" ")[1], status, raw[:300])
        raw, _ = self.send(get(b"http://x/api/password-reset/%E2%82%AC"))
        self.assertTrue(raw.endswith(b'{"valid":false}'), raw)
        raw, _ = self.send(get(b'/api/projects/?a="<\xff'))
        line, headers, body = head_of(raw)
        self.assertEqual(line, b"HTTP/1.1 301 Moved Permanently")
        self.assertEqual(headers, [(b"Content-Type", b"text/html; charset=utf-8"),
                                   (b"Location", b'/api/projects?a="<%ff'), (b"Vary", b"Accept-Encoding"),
                                   (b"Date", b"X"), (b"Content-Length", b"61")])
        self.assertEqual(body, b'<a href="/api/projects?a=&#34;&lt;\xff">Moved Permanently</a>.\n\n')
        raw, _ = self.send(get(b"http://x/api/projects/?", b"POST"))
        self.assertIn(b"\r\nLocation: http://x/api/projects?\r\n", raw)
        for target, location in [(b"/health/", b"/health"), (b"/_app", b"/_app/"), (b"/robots.txt/", b"/robots.txt")]:
            raw, _ = self.send(get(target))
            self.assertIn(b"\r\nLocation: " + location + b"\r\n", raw)
            self.assertNotIn(b"X-Frame-Options", raw)

    def test_head(self):
        """HEAD runs the handler a GET of the same path would get from gin's HEAD tree; the reply
        keeps a declared Content-Length or the length of a short body, and drops the body."""
        shell = len(self.send(get(b"/spa"))[0].partition(b"\r\n\r\n")[2])
        for target, line, extra in [
            (b"/spa", b"200 OK", [(b"Content-Length", str(shell).encode())]),
            (b"/api/has-organizations", b"404 Not Found", []),
            (b"/_app", b"307 Temporary Redirect", []),
            (b"/_app/nonexistent.js", b"404 Not Found", []),
            (b"/robots.txt", b"200 OK", []),
            (b"/_app/version.json", b"200 OK", []),
        ]:
            with self.subTest(target=target):
                raw, closed = self.send(get(target, b"HEAD"))
                self.assertFalse(closed)
                status, headers, body = head_of(raw)
                self.assertEqual(status, b"HTTP/1.1 " + line)
                self.assertEqual(body, b"")
                for h in extra:
                    self.assertIn(h, headers)
                self.assertNotIn(b"Transfer-Encoding", dict(headers))
        status, headers, _ = head_of(self.send(get(b"/api/has-organizations", b"HEAD"))[0])
        self.assertEqual(headers, NOT_FOUND)
        status, headers, _ = head_of(self.send(get(b"/_app", b"HEAD"))[0])
        self.assertEqual(headers, [(b"Content-Type", b"text/html; charset=utf-8"), (b"Location", b"/_app/"),
                                   (b"Vary", b"Accept-Encoding"), (b"Date", b"X")])
        status, headers, _ = head_of(self.send(get(b"/robots.txt", b"HEAD"))[0])
        self.assertIn((b"Content-Type", b"application/octet-stream"), headers)
        status, headers, _ = head_of(self.send(get(b"/_app/version.json", b"HEAD"))[0])
        self.assertEqual(headers[:3], [(b"Cache-Control", b"no-cache"), (b"Content-Length", headers[1][1]),
                                       (b"Content-Security-Policy", SECURITY[0][1])])
        status, headers, _ = head_of(self.send(get(b"/api/has-organizations", b"HEAD", proto=b"HTTP/1.0"))[0])
        self.assertEqual(status, b"HTTP/1.0 404 Not Found")

    def test_framing(self):
        """A short answer gets a Content-Length after Date, a long one is chunked, and c.Data
        declares its length among the handler's headers."""
        raw, closed = self.send(get(b"/api/has-organizations"))
        status, headers, body = head_of(raw)
        self.assertEqual((status, body, closed), (b"HTTP/1.1 200 OK", b'{"hasOrganizations":true}', False))
        self.assertEqual(headers, [SECURITY[0], JSON] + SECURITY[1:] + [(b"Date", b"X"), (b"Content-Length", b"25")])
        auth = b"Authorization: Bearer " + self.c.token.encode() + b"\r\n"
        dashboard = self.c.call("GET", "dashboards", scoped=True)["dashboards"][0]["id"]
        target = f"/api/dashboards/{dashboard}?projectId={self.c.project}".encode()
        raw, _ = self.send(get(target, headers=auth))
        status, headers, body = head_of(raw)
        self.assertEqual(headers[-2:], [(b"Date", b"X"), (b"Transfer-Encoding", b"chunked")])
        templates = json.loads(dechunk(body))
        self.assertGreater(len(json.dumps(templates)), 2048)
        raw, _ = self.send(get(target, headers=auth + b"Accept-Encoding: gzip\r\n"))
        status, headers, body = head_of(raw)
        self.assertIn((b"Content-Encoding", b"gzip"), headers)
        size = dict(headers).get(b"Content-Length")
        self.assertEqual(json.loads(gzip.decompress(body if size else dechunk(body))), templates)
        raw, _ = self.send(get(b"/", headers=b"Accept-Encoding: gzip, deflate, br, zstd\r\n"))
        status, headers, body = head_of(raw)
        self.assertEqual(headers[-2:], [(b"Date", b"X"), (b"Transfer-Encoding", b"chunked")])
        self.assertIn((b"Content-Encoding", b"zstd"), headers)
        self.assertNotIn(b"Content-Length", dict(headers))
        try:
            from compression import zstd
            self.assertTrue(zstd.decompress(dechunk(body)).startswith(b"<!doctype html>"))
        except ImportError:
            pass
        raw, _ = self.send(get(b"/_app/version.json", headers=b"Accept-Encoding: gzip\r\n"))
        status, headers, body = head_of(raw)
        self.assertEqual(headers[:2], [(b"Cache-Control", b"no-cache"), (b"Content-Length", str(len(body)).encode())])
        self.assertNotIn(b"Content-Encoding", dict(headers))
        raw, _ = self.send(b"OPTIONS * HTTP/1.1\r\nHost: x\r\n\r\n")
        self.assertEqual(raw, b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nDate: X\r\n\r\n")
        self.assertNotIn(b"\r\nServer:", raw)

    def test_connections(self):
        """Keep-alive, pipelining, HTTP/1.0, and bodies a handler left unread."""
        raw, closed = self.send(get(b"/api/has-organizations") + get(b"/version") + get(b"/spa", b"HEAD"))
        self.assertEqual(raw.count(b"HTTP/1.1 "), 3)
        self.assertFalse(closed)
        raw, closed = self.send(get(b"/api/has-organizations", proto=b"HTTP/1.0"))
        self.assertTrue(raw.startswith(b"HTTP/1.0 200 OK") and closed)
        self.assertNotIn(b"Connection", raw)
        raw, closed = self.send(get(b"/api/has-organizations", headers=b"Connection: keep-alive\r\n", proto=b"HTTP/1.0"))
        self.assertIn(b"\r\nContent-Length: 25\r\nConnection: keep-alive\r\n\r\n", raw)
        self.assertFalse(closed)
        raw, closed = self.send(get(b"/", headers=b"Connection: keep-alive\r\n", proto=b"HTTP/1.0"))
        self.assertIn(b"\r\nConnection: keep-alive\r\n\r\n<!doctype", raw)
        raw, closed = self.send(get(b"/api/has-organizations", headers=b"Connection: close\r\n"))
        self.assertIn(b"\r\nContent-Length: 25\r\nConnection: close\r\n\r\n", raw)
        self.assertTrue(closed)
        for size, keep in [(10, True), (200 << 10, True), (300 << 10, False)]:
            with self.subTest(size=size):
                data = (b"POST /api/projects HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer bad\r\nContent-Length: "
                        + str(size).encode() + b"\r\n\r\n" + b"x" * size + get(b"/version"))
                raw, closed = self.send(data, idle=1)
                self.assertEqual(raw.count(b"HTTP/1.1 "), 2 if keep else 1)
                self.assertEqual(b"\r\nConnection: close\r\n\r\n" in raw, not keep)
                self.assertEqual(closed, not keep)
        raw, closed = self.send(b"POST /api/login HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\n"
                                b"Expect: 100-continue\r\nContent-Length: 2\r\n\r\n", idle=1)
        self.assertEqual(raw, b"HTTP/1.1 100 Continue\r\n\r\n")
        raw, closed = self.send(get(b"/spa", headers=b"Expect: tea\r\n"))
        self.assertEqual((raw, closed), (b"HTTP/1.1 417 Expectation Failed\r\nConnection: close\r\nDate: X\r\nContent-Length: 0\r\n\r\n", True))
        raw, closed = self.send(b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n")
        self.assertIn(b"\r\nDate: X\r\nConnection: close\r\n\r\n<!doctype", raw)
        self.assertTrue(closed)

    def test_cut_bodies(self):
        """A body that breaks off: what each kind of handler made of the error Go's body reader
        returned, and whether the reply says the connection closes: it does unless the handler
        read a short Content-Length body to its early end."""
        browser = self.c.call("POST", "projects", {"name": "Web", "framework": "react"}, scoped=True, status=201)["token"]
        bad, short = b"Transfer-Encoding: chunked\r\n\r\nzz\r\n", b"Content-Length: 50\r\n\r\n"
        def post(path, token, tail, kind=b"application/json"):
            return (b"POST /api/" + path + b"?projectId=" + self.c.project.encode() + b" HTTP/1.1\r\nHost: x\r\n"
                    b"Authorization: Bearer " + token.encode() + b"\r\nContent-Type: " + kind + b"\r\n" + tail)
        app, ingest = self.c.token, self.c.ingest
        for data, status, body, close in [
            (post(b"logs", app, bad), b"400", b'{"error":"invalid byte in chunk length"}', True),
            (post(b"logs", app, b"Transfer-Encoding: chunked\r\n\r\n5\r\n{\"a\""), b"400", b'{"error":"unexpected EOF"}', True),
            (post(b"logs", app, short + b'{"a":1}'), b"400", None, True),
            (post(b"logs", app, short + b'{"a":'), b"400", b'{"error":"unexpected EOF"}', False),
            (post(b"dashboards", app, short + b'{"a":1}'), b"400", b'{"error":"Could not read request body"}', False),
            (post(b"distributed-traces/" + b"1" * 32, app, bad), b"400", b'{"error":"Invalid distributed trace request"}', True),
            (post(b"projects/source-map-token", app, bad), b"200", None, True),
            (post(b"otel/v1/traces", ingest, bad), b"400", b'{"error":"invalid byte in chunk length"}', True),
            (post(b"otel/v1/traces", ingest, short + b"{}"), b"400", b'{"error":"Could not read request body"}', False),
            (post(b"otel/v1/traces", ingest, b"Content-Encoding: gzip\r\n" + bad), b"400",
             b'{"error":"failed to create gzip reader: invalid byte in chunk length"}', True),
            (post(b"report", ingest, b"Content-Encoding: gzip\r\n" + bad), b"400", b'{"error":"Invalid gzip"}', True),
            (post(b"report", ingest, b"Content-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n12\r\n" + gzip.compress(b"{}" * 40)[:18]
                  + b"\r\nzz\r\n"), b"400", b'{"error":"invalid byte in chunk length"}', True),
            (post(b"profiles/ingest", ingest, bad), b"400", b'{"error":"failed to read request body"}', True),
            (post(b"otel/v1/opamp", browser, bad, b"application/x-protobuf"), b"400", b"\x12\x13\x08\x01\x12\x0funreadable body", True),
        ]:
            with self.subTest(data=data[data.index(b" ") + 1:data.index(b"?")]):
                raw, closed = self.send(data, idle=1, half=True)
                line, headers, got = head_of(raw)
                self.assertEqual(line, b"HTTP/1.1 " + status + {b"200": b" OK", b"400": b" Bad Request"}[status])
                self.assertTrue(closed)
                self.assertEqual((b"Connection", b"close") in headers, close)
                self.assertIn((b"Content-Length", str(len(got)).encode()), headers)
                if body is not None:
                    self.assertEqual(got, body)

    def test_rejections(self):
        """What the server answers by itself before any handler runs."""
        text = lambda code, message: (b"HTTP/1.1 " + code + b"\r\nContent-Type: text/plain; charset=utf-8\r\n"
                                      b"Connection: close\r\n\r\n" + message)
        for data, answer in [
            (b"GET / HTTP/1.1\r\n\r\n", text(b"400 Bad Request: missing required Host header", b"400 Bad Request: missing required Host header")),
            (b"GET / HTTP/1.1\r\nHost: a b\r\n\r\n", text(b"400 Bad Request: malformed Host header", b"400 Bad Request: malformed Host header")),
            (b"GET / HTTP/1.1\r\nHost : x\r\n\r\n", text(b"400 Bad Request: missing required Host header", b"400 Bad Request: missing required Host header")),
            (b"GET / HTTP/1.1\r\nHost: x\r\nBad Header: 1\r\n\r\n", text(b"400 Bad Request: invalid header name", b"400 Bad Request: invalid header name")),
            (b"GET / HTTP/2.0\r\nHost: x\r\n\r\n", text(b"505 HTTP Version Not Supported: unsupported protocol version", b"505 HTTP Version Not Supported: unsupported protocol version")),
            (b"GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", BAD),
            (b"GET / HTTP/1.1\r\nHost: x\r\nX: a\x01b\r\n\r\n", BAD),
            (b"G@T / HTTP/1.1\r\nHost: x\r\n\r\n", BAD),
            (b"GET / HTTP/1\r\nHost: x\r\n\r\n", BAD),
            (b"GET / HTTP/1.1\r\n Host: x\r\n\r\n", BAD),
            (b"GET / HTTP/1.1\r\nHost: x\r\nNoColon\r\n\r\n", BAD),
            (b"POST /api/login HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\n{}", BAD),
            (b"POST /api/login HTTP/1.1\r\nHost: x\r\nContent-Length: +2\r\n\r\n{}", BAD),
            (b"POST /api/login HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\n", text(b"501 Not Implemented", b"Unsupported transfer encoding")),
            (b"POST /api/login HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: Content-Length\r\n\r\n0\r\n\r\n", BAD),
            (b"GET / HTTP/1.1\r\nHost: x\r\nX-Big: " + b"a" * ((1 << 20) + 4096) + b"\r\n\r\n", text(b"431 Request Header Fields Too Large", b"431 Request Header Fields Too Large")),
            (b"GET / HTTP/1.1\r\nHost: x\r\n" + b"X-Many: 1\r\n" * 501 + b"\r\n", text(b"431 Request Header Fields Too Large", b"431 Request Header Fields Too Large")),
            (b"GET / HTTP/1.1\r\n  " + b"x" * 100 + b"\r\n\r\n", text(b"431 Request Header Fields Too Large", b"431 Request Header Fields Too Large")),
        ]:
            with self.subTest(data=data[:60]):
                raw, closed = self.send(data, idle=1)
                self.assertEqual(raw, answer)
                self.assertTrue(closed)
        for chunk in [b"zz\r\n{}", b"2\n{}", b"2\r\n{}XX"]:
            raw, closed = self.send(b"POST /api/login HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" + chunk + b"\r\n0\r\n\r\n")
            self.assertTrue(raw.startswith(b"HTTP/1.1 400 Bad Request\r\n") and closed)
            self.assertTrue(raw.endswith(b'\r\n\r\n{"error":"Could not read request body"}'), raw)
        for data in [b"GET / HTTP/1.1\r\nHost: x\r\nX: a\r\n folded\r\n\r\n", b"BREW /spa HTTP/1.1\r\nHost: x\r\n\r\n",
                     b"GET / HTTP/1.1\r\nHost: x\r\n" + b"X-Many: 1\r\n" * 498 + b"\r\n",
                     b"POST /api/login HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\nTransfer-Encoding: Chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n"]:
            with self.subTest(data=data[:60]):
                raw, closed = self.send(data)
                self.assertFalse(closed)
                self.assertRegex(raw.split(b"\r\n")[0], rb"HTTP/1.1 (200|401)")


if __name__ == "__main__":
    unittest.main()
