"""Mobile build selection, retracing and stable grouping against the Go server."""
import hashlib
from pathlib import Path
import unittest
from server import AT, PAGE, WINDOW, fresh, iso, logs

R8 = Path(__file__).resolve().parents[2] / "backend/app/symbolicator/android/fixtures/r8"
BUILD = "6A8CB813-45F6-3652-AD33-778FD1EAB196"


class Mobile(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register(framework="android")
        self.token = self.c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]

    def upload(self, build=BUILD, status=200, token=None):
        data = (R8 / "mapping.txt").read_text()
        body = f'--test\r\nContent-Disposition: form-data; name="files"; filename="mapping.txt"\r\n\r\n{data}\r\n'
        if build:
            body += f'--test\r\nContent-Disposition: form-data; name="proguard_uuid"\r\n\r\n{build}\r\n'
        response = self.c.call("POST", "symbols/upload", (body+"--test--\r\n").encode(),
                               token=token or self.token, status=status,
                               headers={"Content-Type":"multipart/form-data; boundary=test"})
        if status == 200:
            self.assertEqual(response, {"uploaded":1})

    def send(self, stacks, build=BUILD):
        rows = [dict(recordedAt=iso(AT+i), stackTrace=stack) for i, stack in enumerate(stacks)]
        self.c.call("POST", "report", dict(proguardUuid=build, collectionFrames=[dict(stackTraces=rows)]), token=self.c.ingest)

    def read(self):
        return self.c.call("POST", "exception-stack-traces", {**PAGE,**WINDOW}, scoped=True)["data"]

    def test_android(self):
        self.upload(token=self.c.ingest,status=401)
        self.upload("",400)
        self.upload("zzzz",422)
        self.upload()
        raw = (R8 / "obfuscated.txt").read_text()
        self.send([raw], "0000")
        self.send([raw])
        self.assertEqual({r["stackTrace"].strip() for r in self.read()}, {raw.strip(), (R8 / "expected.txt").read_text().strip()})

    def test_otel(self):
        self.upload()
        payload = logs(1)
        res = payload["resourceLogs"][0]
        res["resource"]["attributes"].extend(
            dict(key=k,value=dict(stringValue=v)) for k,v in
            [("telemetry.sdk.language","kotlin"),("app.debug.proguard_uuid",BUILD)])
        res["scopeLogs"][0]["logRecords"][0].update(eventName="exception",attributes=[
            dict(key="exception.stacktrace",value=dict(stringValue=(R8 / "obfuscated.txt").read_text()))])
        self.c.call("POST", "otel/v1/logs", payload, token=self.c.ingest)
        self.assertEqual(self.read()[0]["stackTrace"].strip(),(R8 / "expected.txt").read_text().strip())

    def test_grouping(self):
        cases = {
            "NativeCrash\nlibcart.so Cart::buy(int)": [
                f"NativeCrash: SIGABRT\n#00 pc 000ab /apex/libc.so (abort+12)\n#01 pc 0000 /data/app/{x}/base.apk!libcart.so (Cart::buy(int)+{x}) (BuildId: ab)" for x in (111,222)],
            "ApplicationNotResponding\ncom.shop.Cart.save": [
                f"ApplicationNotResponding: {i}\n  at android.os.Looper.loop(Looper.java:10)\n at com.shop.Cart.save(Cart.java:{i})" for i in (42,43)],
            "AppHang\nCart+0xab": [f"AppHang: 20s\n#0 UIKitCore+0x{v}\n#1 {BUILD} 0x00AB Cart" for v in (1,2)],
            "WatchdogTermination\nCart.open()": ["WatchdogTermination: slow\n#0 UIKitCore+0x01\n#1 Cart.open() (Cart.swift:3)"],
            "AppHang\nAppHang: <n> seconds <hex>": ["AppHang: 13 seconds 0x0042","AppHang: 20 seconds 0x12"],
        }
        self.send([s for stacks in cases.values() for s in stacks])
        self.assertEqual({r["exceptionHash"]:r["count"] for r in self.read()},
                         {hashlib.sha256(k.encode()).hexdigest()[:16]:len(v) for k,v in cases.items()})


if __name__ == "__main__":
    unittest.main()
