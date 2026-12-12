"""Resolve the same Mach-O and Dart DWARF files as the Go fixture tests."""
import re
import unittest
from pathlib import Path
from server import AT, PAGE, WINDOW, fresh, iso, logs

FIXTURES = Path(__file__).resolve().parents[2] / "backend/app/symbolicator"
IOS = FIXTURES / "ios/fixtures/sample"


class Dwarf(unittest.TestCase):
    def start(self, framework):
        self.c = self.enterContext(fresh())
        self.c.register(framework=framework)
        self.token = self.c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]

    def upload(self, data, name, status=200, **fields):
        form = b""
        for key, value in fields.items():
            form += f'--test\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode()
        form += f'--test\r\nContent-Disposition: form-data; name="files"; filename="{name}"\r\n\r\n'.encode()
        response = self.c.call("POST", "symbols/upload", form + data + b"\r\n--test--\r\n",
                               token=self.token, status=status,
                               headers={"Content-Type": "multipart/form-data; boundary=test"})
        if status == 200:
            self.assertEqual(response, {"uploaded": 1})

    def check_stack(self, fixture, language=None):
        trace = (fixture / "trace.txt").read_text()
        if language == "swift":
            trace = trace.replace("2dd71042118432be8f92dd4e3d3fe24a","3185fc2b69b738638f132803dac76198")
        expected = trace.split("***")[0].rstrip() + "\n" + "\n".join(
            f"#{index}  {line}" for index, line in enumerate((fixture/"expected.txt").read_text().splitlines()[:50]))
        if language:
            doc = logs(1)
            res = doc["resourceLogs"][0]
            res["resource"]["attributes"].append(dict(key="telemetry.sdk.language", value=dict(stringValue=language)))
            res["scopeLogs"][0]["logRecords"][0].update(eventName="exception", attributes=[
                dict(key="exception.stacktrace", value=dict(stringValue=trace))])
            self.c.call("POST", "otel/v1/logs", doc, token=self.c.ingest)
        else:
            row = dict(recordedAt=iso(AT), stackTrace=trace)
            self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=self.c.ingest)
        stacks = self.c.call("POST", "exception-stack-traces", {**PAGE, **WINDOW}, scoped=True)["data"]
        self.maxDiff = 4000
        self.assertIn(expected, [row["stackTrace"].strip() for row in stacks])

    def test_ios(self):
        self.start("ios")
        self.upload(b"\xcf\xfa\xed\xfebroken", "bad", 422)
        self.upload((IOS / "sample.dsym").read_bytes(), "sample")
        self.check_stack(IOS)

    def test_fat(self):
        self.start("ios")
        self.upload((IOS / "sample_fat.dsym").read_bytes(), "sample")
        self.check_stack(IOS, "swift")

    def test_dart(self):
        self.start("flutter")
        for fixture in sorted((FIXTURES/"dart/fixtures").glob("dartaot-*")):
            with self.subTest(sdk=fixture.name):
                data = (fixture/"app.debug.elf").read_bytes()
                self.upload(data, "app.symbols", 400)
                self.upload(data, "app-arm64.symbols", 422, debug_id="abcd")
                self.upload(data, "app-arm64.symbols")
                self.check_stack(fixture)

    def test_flutter(self):
        self.start("flutter")
        fixture, = (FIXTURES/"dart/fixtures").glob("flutter-*")
        data = (fixture/"app.darwin-arm64.symbols").read_bytes()
        debug = re.search("build_id: '(.+)'", (fixture/"trace.txt").read_text())[1]
        self.upload(data, "app.symbols", 400, arch="arm64")
        self.upload(data, "app.symbols", 400, arch="../", debug_id=debug)
        self.upload(data, "app.symbols", arch="aarch64", debug_id=debug.upper())
        self.check_stack(fixture, "dart")


if __name__ == "__main__":
    unittest.main()
