"""What each upload route answers to bodies that are empty, broken or of an unknown shape."""
import gzip
import json
import unittest
from server import fresh

NATIVE = ("report", "recordings")
OTLP = ("otel/v1/logs", "otel/v1/traces", "otel/v1/metrics", "otel/v1development/profiles")
PROTOBUF = "application/x-protobuf"


class Wire(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh(REPORT_MAX_BODY_MB="1"))
        self.c.register()

    def post(self, signal, body, mime="application/json", encoding=""):
        headers = {"Content-Type": mime, "Authorization": "Bearer " + self.c.ingest, "Content-Encoding": encoding}
        self.c.conn.request("POST", "/api/" + signal, body, headers)
        response = self.c.conn.getresponse()
        return response.status, response.getheader("content-type", ""), response.read()

    def test_json(self):
        for signal in OTLP + ("report",):
            for body, encoding in [(b"{}", ""), (b'{"other":42}', ""), (gzip.compress(b"{}"), "gzip"),
                                   (gzip.compress(b"{}"), "GZip")]:
                with self.subTest(signal=signal, body=body):
                    status, mime, answer = self.post(signal, body, encoding=encoding)
                    self.assertEqual((status, mime), (200, "application/json"), answer)
                    json.loads(answer)

    def test_refused(self):
        for signal in OTLP + NATIVE:
            for body, encoding in [(b"", ""), (b"null", ""), (b"{", ""), (b"bad gzip body", "gzip"),
                                   (gzip.compress(b"{}")[:-4], "gzip")]:
                with self.subTest(signal=signal, body=body):
                    status, mime, answer = self.post(signal, body, encoding=encoding)
                    self.assertEqual((status, mime), (400, "application/json"), answer)
                    self.assertTrue(json.loads(answer)["error"])

    def test_protobuf(self):
        for signal in OTLP:
            # An empty message and one with a field of a later version.
            for body, encoding in [(b"", ""), (gzip.compress(b""), "gzip"), (b"\x78\x02", "")]:
                with self.subTest(signal=signal, body=body):
                    self.assertEqual(self.post(signal, body, PROTOBUF, encoding), (200, PROTOBUF, b""))
            self.assertEqual(self.post(signal, b"\x80", PROTOBUF)[0], 400)


if __name__ == "__main__":
    unittest.main()
