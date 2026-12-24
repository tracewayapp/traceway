"""HTTP/1.x on raw sockets: request targets, HEAD, framing, connection reuse, bodies that break off and
requests no handler sees."""
import gzip
import json
import socket
import threading
import time
import unittest

from server import fresh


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
    return out, closed


def get(target, method=b"GET", headers=b"", proto=b"HTTP/1.1"):
    return method + b" " + target + b" " + proto + b"\r\nHost: x\r\n" + headers + b"\r\n"


def parse(raw):
    """The status, the headers by lower-case name and the body as it was sent."""
    head, _, body = raw.partition(b"\r\n\r\n")
    status, *lines = head.decode().split("\r\n")
    return int(status.split()[1]), {k.lower(): v for k, v in (line.split(": ", 1) for line in lines)}, body


def dechunk(body):
    out = b""
    while True:
        size, _, rest = body.partition(b"\r\n")
        n = int(size, 16)
        if n == 0:
            return out
        out, body = out + rest[:n], rest[n + 2:]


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
        """Any byte in a path or a query is answered, by a handler or with 400."""
        auth = b"Authorization: Bearer " + self.c.token.encode() + b"\r\n"
        project = self.c.project.encode()
        for byte in range(256):
            if byte in b"\r\n":
                continue
            b = bytes([byte])
            for target in (b"/api/dashboards/" + b + b"?projectId=" + project, b"/spa/" + b, b"/_app/" + b,
                           b"/api/logs?projectId=" + project + b"&x=" + b):
                with self.subTest(target=target):
                    status, _, _ = parse(self.send(get(target, headers=auth), idle=5, total=5, half=True)[0])
                    self.assertIn(status, (200, 400, 404, 405, 307))

    def test_head(self):
        """HEAD answers what GET does, without the body."""
        for target in (b"/spa", b"/api/has-organizations", b"/_app/nonexistent.js", b"/_app/version.json", b"/version"):
            with self.subTest(target=target):
                raw, closed = self.send(get(target, b"HEAD"))
                status, headers, body = parse(raw)
                self.assertEqual((body, closed), (b"", False))
                full, reference, _ = parse(self.send(get(target))[0])
                self.assertEqual(status, full)
                self.assertEqual(headers.get("content-type"), reference.get("content-type"))
                if "content-length" in headers and "content-length" in reference:
                    self.assertEqual(headers["content-length"], reference["content-length"])

    def test_headers(self):
        raw, closed = self.send(get(b"/api/has-organizations"))
        status, headers, body = parse(raw)
        self.assertEqual((status, body, closed), (200, b'{"hasOrganizations":true}', False))
        self.assertNotIn("server", headers)
        for name, value in {"content-type": "application/json", "content-length": "25",
                            "content-security-policy": "frame-ancestors 'none'; base-uri 'self'; form-action 'self'",
                            "referrer-policy": "strict-origin-when-cross-origin", "x-content-type-options": "nosniff",
                            "x-frame-options": "DENY"}.items():
            self.assertEqual(headers[name], value)

    def test_compression(self):
        """A long answer is compressed for who can read it, and only then."""
        auth = b"Authorization: Bearer " + self.c.token.encode() + b"\r\n"
        dashboard = self.c.call("GET", "dashboards", scoped=True)["dashboards"][0]["id"]
        target = f"/api/dashboards/{dashboard}?projectId={self.c.project}".encode()

        def content(headers, body):
            return dechunk(body) if headers.get("transfer-encoding") == "chunked" else body
        _, headers, body = parse(self.send(get(target, headers=auth))[0])
        self.assertNotIn("content-encoding", headers)
        plain = json.loads(content(headers, body))
        _, headers, body = parse(self.send(get(target, headers=auth + b"Accept-Encoding: gzip\r\n"))[0])
        self.assertEqual(headers["content-encoding"], "gzip")
        self.assertEqual(json.loads(gzip.decompress(content(headers, body))), plain)
        _, headers, _ = parse(self.send(get(b"/version", headers=b"Accept-Encoding: gzip\r\n"))[0])
        self.assertNotIn("content-encoding", headers)

    def test_connections(self):
        """Keep-alive, pipelining, HTTP/1.0, and bodies a handler left unread."""
        raw, closed = self.send(get(b"/api/has-organizations") + get(b"/version") + get(b"/spa", b"HEAD"))
        self.assertEqual((raw.count(b"HTTP/1.1 200 OK"), closed), (3, False))
        raw, closed = self.send(get(b"/api/has-organizations", proto=b"HTTP/1.0"))
        self.assertTrue(raw.startswith(b"HTTP/1.0 200 OK") and closed)
        raw, closed = self.send(get(b"/version", headers=b"Connection: keep-alive\r\n", proto=b"HTTP/1.0"))
        self.assertEqual((parse(raw)[1]["connection"], closed), ("keep-alive", False))
        raw, closed = self.send(get(b"/version", headers=b"Connection: close\r\n"))
        self.assertEqual((parse(raw)[1]["connection"], closed), ("close", True))
        for size, keep in [(10, True), (200 << 10, True), (300 << 10, False)]:
            with self.subTest(size=size):
                data = (b"POST /api/projects HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer bad\r\nContent-Length: "
                        + str(size).encode() + b"\r\n\r\n" + b"x" * size + get(b"/version"))
                raw, closed = self.send(data, idle=1)
                self.assertEqual((raw.count(b"HTTP/1.1 "), closed), (2 if keep else 1, not keep))

    def test_expected_bodies(self):
        """A client that asks first is told to go on once the body is wanted."""
        raw, _ = self.send(b"POST /api/login HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\n"
                           b"Expect: 100-continue\r\nContent-Length: 2\r\n\r\n", idle=1)
        self.assertEqual(raw, b"HTTP/1.1 100 Continue\r\n\r\n")

    def test_cut_bodies(self):
        """A body that breaks off is refused by every kind of handler, and its connection closes."""
        browser = self.c.call("POST", "projects", {"name": "Web", "framework": "react"}, scoped=True, status=201)["token"]
        app, ingest = self.c.token, self.c.ingest
        for path, token, kind in [("logs", app, "application/json"), ("dashboards", app, "application/json"),
                                  ("otel/v1/traces", ingest, "application/json"), ("report", ingest, "application/json"),
                                  ("profiles/ingest", ingest, "application/octet-stream"),
                                  ("otel/v1/opamp", browser, "application/x-protobuf")]:
            head = (f"POST /api/{path}?projectId={self.c.project} HTTP/1.1\r\nHost: x\r\n"
                    f"Authorization: Bearer {token}\r\nContent-Type: {kind}\r\n").encode()
            for tail in [b"Transfer-Encoding: chunked\r\n\r\nzz\r\n", b'Transfer-Encoding: chunked\r\n\r\n5\r\n{"a"',
                         b'Content-Length: 50\r\n\r\n{"a":1}',
                         b"Content-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n"]:
                with self.subTest(path=path, tail=tail):
                    raw, closed = self.send(head + tail, idle=1, half=True)
                    self.assertTrue(closed)
                    if raw:
                        self.assertEqual(parse(raw)[0], 400)

    def test_rejections(self):
        """What is no HTTP is refused before any handler runs, and the connection closes."""
        login = b"POST /api/login HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\n"
        for data in [b"GET / HTTP/1.1\r\nHost : x\r\n\r\n", b"GET / HTTP/1.1\r\nHost: x\r\nBad Header: 1\r\n\r\n",
                     b"GET / HTTP/1.1\r\nHost: x\r\nX: a\x01b\r\n\r\n", b"G@T / HTTP/1.1\r\nHost: x\r\n\r\n",
                     b"GET / HTTP/1\r\nHost: x\r\n\r\n", b"GET / HTTP/1.1\r\nHost: x\r\nNoColon\r\n\r\n",
                     login + b"Content-Length: 2\r\nContent-Length: 3\r\n\r\n{}",
                     login + b"Content-Length: +2\r\n\r\n{}", login + b"Transfer-Encoding: gzip\r\n\r\n"]:
            with self.subTest(data=data[:60]):
                raw, closed = self.send(data, idle=1)
                self.assertEqual((parse(raw)[0], closed), (400, True))
        for chunk in [b"zz\r\n{}", b"2\r\n{}XX"]:
            raw, closed = self.send(login + b"Transfer-Encoding: chunked\r\n\r\n" + chunk + b"\r\n0\r\n\r\n")
            self.assertEqual((parse(raw)[0], closed), (400, True))
        raw, closed = self.send(login + b"Transfer-Encoding: Chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n")
        self.assertEqual((parse(raw)[0], closed), (401, False))


if __name__ == "__main__":
    unittest.main()
