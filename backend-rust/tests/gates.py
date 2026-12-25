"""Hold partial HTTP requests open to observe when each slot is acquired and released."""
from contextlib import contextmanager, ExitStack
from http.client import HTTPConnection
import time
import unittest
from server import fresh


@contextmanager
def partial(c, path, token, length=2):
    conn = HTTPConnection("127.0.0.1", c.conn.port, timeout=5)
    proto = path.endswith("opamp")
    try:
        conn.request("POST", "/api/"+path, b"\x08" if proto else b"{",
                     {"Content-Length":str(length), "Authorization":"Bearer "+token,
                      "Content-Type":"application/x-protobuf" if proto else "application/json"})
        time.sleep(.15)
        yield conn
    finally:
        conn.close()


class Gates(unittest.TestCase):
    def start(self, budget="0"):
        c = self.enterContext(fresh(INGEST_MAX_CONCURRENT="1", INGEST_ADMISSION_WAIT_SECONDS="0",
            INGEST_PREFETCH_BUDGET_MB=budget, CLIENT_METRICS_MAX_CONCURRENT="1",
            OPAMP_MAX_CONCURRENT="1", HEALTH_DEEP_TOKEN="test-operator-key"))
        c.register()
        c.web = c.call("POST", "projects", dict(name="Browser",framework="react"), scoped=True,status=201)["token"]
        return c

    def busy(self, c, path, token, message, retry="2"):
        before = time.monotonic()
        result = c.call("POST", path, {}, token=token, status=503)
        self.assertEqual(result, {"error":message})
        self.assertEqual(c.last_headers.get("Retry-After"), retry)
        return time.monotonic()-before

    def rejected(self, c):
        return c.call("GET", "health/deep", token="test-operator-key")["ingestRejected"]

    def test_ingest(self):
        c = self.start()
        paths = ["otel/v1/logs","otel/v1/traces","otel/v1/metrics","otel/v1development/profiles",
                 "recordings","profiles/ingest","report"]
        with partial(c,"report",c.ingest) as held:
            for path in paths:
                self.busy(c,path,c.ingest,"ingest saturated, retry later")
            c.call("POST","otel/v1/metrics",{},token=c.web)
            self.assertEqual(self.rejected(c),len(paths))
            held.send(b"}")
            self.assertEqual(held.getresponse().status,200)
        c.call("POST","report",{},token=c.ingest)

    def test_clients(self):
        c = self.start()
        with partial(c,"otel/v1/metrics",c.web):
            self.busy(c,"otel/v1/metrics",c.web,"metrics ingest is busy","60")
            c.call("POST","otel/v1/metrics",{},token=c.ingest)
        self.assertEqual(self.rejected(c),0)

    def test_opamp(self):
        c = self.start()
        with partial(c,"otel/v1/opamp",c.web):
            elapsed = self.busy(c,"otel/v1/opamp",c.web,"remote config is busy, retry later","60")
            self.assertGreaterEqual(elapsed,.9)
            self.assertLess(elapsed,3)
            c.call("POST","report",{},token=c.ingest)
        self.assertEqual(self.rejected(c),0)

    def test_prefetch(self):
        c = self.start("1")
        quarter = 1 << 18
        with ExitStack() as held:
            for i in range(4):
                held.enter_context(partial(c,"report" if i%2 else "otel/v1/logs", c.ingest,quarter))
                c.call("POST","report",{},token=c.ingest)
            with partial(c,"report",c.ingest):
                self.busy(c,"report",c.ingest,"ingest saturated, retry later")
        time.sleep(.1)
        with partial(c,"report",c.ingest,quarter):
            c.call("POST","report",{},token=c.ingest)
        with partial(c,"report",c.ingest,quarter+1):
            self.busy(c,"otel/v1/traces",c.ingest,"ingest saturated, retry later")


if __name__ == "__main__":
    unittest.main()
