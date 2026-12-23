"""Verify JS stack symbolication via the upload and issue APIs."""
import json
import os
from pathlib import Path
import random
import statistics
import sys
import time
import unittest

from server import AT, PAGE, WINDOW, fresh, iso, logs

FIXTURE = Path(__file__).resolve().parents[2] / "backend/app/services/testdata/sourcemapcache/simple"
DEBUG = "85314830-023f-4cf1-a267-535f4e37bb17"
STACK = "Error: boom\nanonymous()\n    https://site.test/assets/bundle.js?v=3:1:11"
RESOLVED = "Error: boom\nabcd()\n    tests/fixtures/simple/original.js:2:10"


class Symbols(unittest.TestCase):
    def setUp(self):
        self.addCleanup(os.umask, os.umask(0o022))
        self.c = self.enterContext(fresh())
        self.c.register(framework="react")
        self.token = self.rotate()

    def rotate(self):
        return self.c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]

    def upload(self, name, token=None, status=200):
        source = json.loads((FIXTURE / "minified.js.map").read_text())
        source["debugId"] = DEBUG.upper()
        files = [(name, (FIXTURE / "minified.js").read_text()+"\n//# debugId="+DEBUG),
                 (name+".map", json.dumps(source)), ("ignored.txt", "skip")]
        body = "".join(f'--test\r\nContent-Disposition: form-data; name="files"; filename="{k}"\r\n\r\n{v}\r\n'
                       for k, v in files) + "--test--\r\n"
        response = self.c.call("POST", "sourcemaps/upload", body.encode(), token=token or self.token,
               status=status, headers={"Content-Type":"multipart/form-data; boundary=test"})
        if status == 200:
            self.assertEqual(response, {"uploaded":2})

    def send(self):
        row = dict(recordedAt=iso(AT), stackTrace=STACK, debugIds={"bundle.js":DEBUG})
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=self.c.ingest)

    def verify(self, count):
        rows = self.c.call("POST","exception-stack-traces", {**PAGE,**WINDOW}, scoped=True)["data"]
        self.assertEqual([(r["stackTrace"], r["count"]) for r in rows], [(RESOLVED,count)])

    def test_upload_failures(self):
        import struct

        def part(name, data=b"x", filename=None):
            extra = f'; filename="{filename}"'.encode() if filename is not None else b""
            return b'--test\r\nContent-Disposition: form-data; name="' + name.encode() + b'"' + extra + b"\r\n\r\n" + data + b"\r\n"

        def send(path, body, status, error=None, ctype="multipart/form-data; boundary=test"):
            answer = self.c.call("POST", path, body, token=self.token, status=status, headers={"Content-Type": ctype})
            if error is not None:
                self.assertEqual(answer, dict(error=error))
            return answer
        end = b"--test--\r\n"
        many = "Too many files in one request; split the upload into smaller batches"
        send("sourcemaps/upload", b"".join(part("files", b"x", f"a{i}.js") for i in range(1001)) + end, 422, many)
        send("sourcemaps/upload", b"--test\r\n" + b"".join(b"X-H%d: v\r\n" % i for i in range(10001)) + b"\r\n" + end, 422, many)
        send("sourcemaps/upload", part("files", b"x", "/") + end, 200)
        self.assertEqual(send("sourcemaps/upload", (b"pre\r\n" + part("files", b"x", "dir/a.js") + end).replace(b"\r\n", b"\n"), 200), dict(uploaded=1))
        send("sourcemaps/upload", part("files", b"x", "a.js") + end, 400, "Failed to parse multipart form", "multipart/mixed; boundary=test")
        uuid = struct.pack("<II", 0x1b, 24) + bytes(16)
        header = struct.pack("<IiiIIIII", 0xfeedfacf, 0x0100000c, 0, 0xa, 1, 8, 0, 0)
        for name, data, error in [
                ("bad", b"\xfe\xed\xfa\xce", "bad is not a valid dSYM: not a Mach-O file: unexpected EOF"),
                ("short", header[:28] + struct.pack("<I", 0) + struct.pack("<II", 0x1b, 4),
                 "short is not a valid dSYM: not a Mach-O file: invalid command block size in record at byte 0x20"),
                ("fat", struct.pack(">II", 0xcafebabe, 0), "fat is not a valid dSYM: reading fat Mach-O: file contains no images in record at byte 0x8"),
                ("none.dSYM", header[:16] + struct.pack("<IIII", 0, 0, 0, 0), "none.dSYM is not a valid dSYM: no Mach-O slice with an LC_UUID"),
                ("app-arm64.symbols", b"abcdefgh", "app-arm64.symbols is not a valid Dart symbols file: not an ELF file: cannot read ELF identifier 'EOF' in record at byte 0x0"),
                ("app-arm64.symbols", b"abcdefghijklmnopq", "app-arm64.symbols is not a valid Dart symbols file: not an ELF file: bad magic number '[97 98 99 100]' in record at byte 0x0")]:
            send("symbols/upload", part("files", data, name) + end, 422, error)
        mach = b"\xfe\xed\xfa\xce"
        for extended, shown in [("UTF-8''%+fx.dSYM", "plain"), ("UTF-8''x%41.dSYM", "xA"), ("UTF-8''x%4", "plain"),
                                ("latin1''x%41.dSYM", "plain"), ("UTF-8x%41.dSYM", "plain"), ("UTF-8''%ff.dSYM", "\ufffd")]:
            send("symbols/upload", part("files", mach, 'plain.dSYM"; filename*=' + extended).replace(b'"\r\n', b"\r\n", 1) + end,
                 422, f"{shown}.dSYM is not a valid dSYM: not a Mach-O file: unexpected EOF")
        qp = b'--test\r\nContent-Disposition: form-data; name="files"; filename="app-arm64.symbols"\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n'
        for data, magic in [(b"=+fabcdefghijklmnop", "61 43 102 97"), (b"=zzabcdefghijklmnop", "61 122 122 97"),
                            (b"=fe=+Fabcdefghijklmnop", "254 61 43 70"), (b"ab=\r\ncdefghijklmnopq", "97 98 99 100"),
                            (b"a= b\r\ncdefghijklmnopq", "97 61 32 98"), (b"=4=45=46abcdefghijklmnop", "61 52 69 70")]:
            send("symbols/upload", qp + data + b"\r\n" + end, 422, "app-arm64.symbols is not a valid Dart symbols file: "
                 f"not an ELF file: bad magic number '[{magic}]' in record at byte 0x0")
        send("symbols/upload", qp + b"a\x01b\r\n" + end, 400, "Failed to parse multipart form")
        self.assertEqual(send("symbols/upload", part("files", header[:16] + struct.pack("<IIII", 1, 24, 0, 0) + uuid, "app.dSYM") + end, 200), dict(uploaded=1))
        send("symbols/upload", part("arch", b"arm64") + part("arch", b"!") + part("files", b"x", "app.symbols") + end, 422,
             "app.symbols is not a valid Dart symbols file: not an ELF file: cannot read ELF identifier 'EOF' in record at byte 0x0")

    def test_debug_id_and_rotation(self):
        old = self.token
        self.token = self.rotate()
        self.upload("old.js", old, 401)
        self.upload("old.js", self.c.ingest, 401)
        self.upload("other.js")
        self.send()
        self.verify(1)

    def stack(self, text):
        """The stored stack and hash of one more exception."""
        row = dict(recordedAt=iso(AT), stackTrace=text)
        seen = {r["exceptionHash"]: r["count"] for r in self.rows()}
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=self.c.ingest)
        row, = [r for r in self.rows() if r["count"] != seen.get(r["exceptionHash"], 0)]
        return row["stackTrace"].strip(), row["exceptionHash"]

    def rows(self):
        return self.c.call("POST","exception-stack-traces", {**PAGE,**WINDOW}, scoped=True)["data"] or []

    def files(self, **files):
        body = "".join(f'--test\r\nContent-Disposition: form-data; name="files"; filename="{k.replace("__",".")}"\r\n\r\n{v}\r\n'
                       for k, v in files.items()) + "--test--\r\n"
        self.assertEqual(self.c.call("POST", "sourcemaps/upload", body.encode(), token=self.token, headers={
            "Content-Type":"multipart/form-data; boundary=test"}), {"uploaded":len(files)})

    def test_functions(self):
        """Frames are named by the function around them, and an unnamed source still has a name."""
        webpack = FIXTURE.parent/"webpack"
        self.files(bundle__js=(webpack/"bundle.js").read_text(), bundle__js__map=(webpack/"bundle.js.map").read_text(),
                   e__js__map='{"version":3,"sources":[""],"names":[],"mappings":"AACC"}')
        frames = "".join(f"\nmin()\n    https://site.test/bundle.js:1:{c}" for c in (40, 100, 200))
        self.assertEqual(self.stack("Error: x"+frames)[0], "Error: x\nmin()\n    webpack:///./bar.js:1:18\nmin()\n    webpack:///./foo.js:2:19"
                         "\n__webpack_require__()\n    webpack:///webpack/bootstrap:19:22")
        self.assertEqual(self.stack("Error: x\na()\n    https://site.test/e.js:1:1"),
                         ("Error: x\na()\n    <unknown>:2:2", "bbe75d5153481417"))

    def test_shared_index(self):
        """The compiled index is the one the Go server reads and writes; a broken one is replaced."""
        frame = "Error: x\nmin()\n    https://site.test/app.js:1:11"
        maps = self.stored("sourcemaps", self.c.project)
        self.upload("app.js")
        self.assertIn("abcd()", self.stack(frame)[0])
        for _ in range(50):
            if (maps/"app.js.tw").exists():
                break
            time.sleep(.1)
        built = (maps/"app.js.tw").read_bytes()
        self.assertEqual(built[:8], b"TWSM\1\0\0\0")
        for name, content, function in [("other", built.replace(b"abcd", b"wxyz"), "wxyz()"), ("cut", built[:-1], "abcd()"),
                                        ("version", b"TWSM\2" + built[5:], "abcd()"), ("empty", b"", "abcd()")]:
            with self.subTest(name=name):
                for end in ("", ".map"):
                    (maps/f"{name}.js{end}").write_bytes((maps/f"app.js{end}").read_bytes())
                (maps/f"{name}.js.tw").write_bytes(content)
                self.assertIn(function, self.stack(frame.replace("app.js", name+".js") + f"\nmain()\n    {name}.html:1:1")[0])
                self.assertEqual((maps/f"{name}.js.tw").read_bytes(), content if name == "other" else built)

    def test_file_mode(self):
        """A server running as another user has to be able to read a file, whichever server wrote it."""
        self.upload("app.js")
        self.assertEqual(self.stored("sourcemaps", self.c.project, "app.js.map").stat().st_mode & 0o777, 0o644)

    def test_replay(self):
        from issues import batch, ID, PATH
        self.upload("renamed.js")
        stack="Error: boom\n    at anonymous (https://site.test/assets/bundle.js?v=3:1:11)"
        session="541cce93-0d44-41c4-8bf5-fef5c0042b8a"
        segments=[dict(sessionId=session,segmentIndex=i,exceptionId=ID,
                       events=[dict(type=3,timestamp=(AT+i)*1000)],
                       logs=[dict(level=level,message=stack)]) for i,level in [(3,"warn"),(1,"ERROR")]]
        self.c.call("POST","recordings",dict(segments=segments,debugIds={"bundle.js":DEBUG}),token=self.c.ingest)
        self.c.call("POST","otel/v1/logs",batch(),token=self.c.ingest)
        def detail(key):
            return self.c.call("POST",PATH+"/"+key,{**WINDOW,**PAGE},scoped=True)
        for _ in range(60):
            item=detail("by-id/"+ID)
            if len(item.get("sessionRecording",{}).get("events",[]))==2:
                break
            time.sleep(.1)
        clip=item["sessionRecording"]
        self.assertEqual([x["message"] for x in clip["logs"]],[RESOLVED,stack])
        self.assertEqual([x["timestamp"] for x in clip["events"]],[(AT+1)*1000,(AT+3)*1000])
        self.assertEqual(detail(item["exception"]["exceptionHash"])["sessionRecording"],clip)

    def test_otel_filename_fallback(self):
        self.upload("bundle.js")
        payload = logs(1)
        payload["resourceLogs"][0]["resource"]["attributes"].append(dict(key="telemetry.sdk.language",value=dict(stringValue="nodejs")))
        row = payload["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        row.update(eventName="exception",attributes=[dict(key="exception.stacktrace",value=dict(stringValue="Error: boom\n    at anonymous (https://site.test/assets/bundle.js?v=3:1:11)"))])
        self.c.call("POST", "otel/v1/logs", payload, token=self.c.ingest)
        self.verify(1)

    def stored(self, *path):
        return self.c.directory.joinpath("storage", *path)

    def test_stale_index(self):
        """An upload replaces the index the Go server compiled from the file before it."""
        maps = self.stored("sourcemaps", self.c.project)
        build = "0a1b2c3d-0000-4000-8000-000000000001"
        stale = [maps/"app.js.tw", maps/"by-debug-id"/f"{DEBUG}.js.tw", self.stored("androidmappings", self.c.project, build+".tw")]
        for path in stale:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"stale")
        self.upload("app.js")
        body = (f'--test\r\nContent-Disposition: form-data; name="proguard_uuid"\r\n\r\n{build}\r\n'
                '--test\r\nContent-Disposition: form-data; name="files"; filename="mapping.txt"\r\n\r\n'
                'com.app.Main -> a.a:\n    1:1:void run():7:7 -> a\n\r\n--test--\r\n')
        self.assertEqual(self.c.call("POST", "symbols/upload", body.encode(), token=self.token,
                         headers={"Content-Type":"multipart/form-data; boundary=test"}), {"uploaded":1})
        for _ in range(50):
            left = [path.name for path in stale if path.exists() and path.read_bytes() == b"stale"]
            if not left:
                break
            time.sleep(.1)
        self.assertEqual(left, [])

    def test_large_upload(self):
        """An upload past the 8 MB kept in memory, with a decoded part of its own."""
        large = b"//" + random.Random(1).randbytes(9 << 20) + b"\n//# debugId=" + DEBUG.encode()
        line = b"x=3D" * 18 + b"=\r\n"
        parts = [(b"large.js", b"", large), (b"small.js", b"", b"small"),
                 (b"quoted.js", b"Content-Transfer-Encoding: quoted-printable\r\n", line * 240_000 + b"end")]
        body = b"".join(b'--test\r\nContent-Disposition: form-data; name="files"; filename="' + name + b'"\r\n' + more
                        + b"\r\n" + data + b"\r\n" for name, more, data in parts) + b"--test--\r\n"
        send = lambda body, status: self.c.call("POST", "sourcemaps/upload", body, token=self.token, status=status,
                                                headers={"Content-Type":"multipart/form-data; boundary=test"})
        self.assertEqual(send(body, 200), {"uploaded":3})
        maps = self.stored("sourcemaps", self.c.project)
        self.assertTrue((maps/"large.js").read_bytes() == large)
        self.assertTrue((maps/"by-debug-id"/f"{DEBUG}.js").read_bytes() == large)
        self.assertEqual((maps/"small.js").read_bytes(), b"small")
        self.assertTrue((maps/"quoted.js").read_bytes() == b"x=" * (18 * 240_000) + b"end")
        self.assertEqual(send(body[:-20], 400), {"error":"Failed to parse multipart form"})
        for length, status in [(4095, 200), (4096, 400)]:
            part = b'--test\r\nContent-Disposition: form-data; name="files"; filename="a.js"\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n'
            with self.subTest(length=length):
                send(part + b"y" * length + b"\n\r\n--test--\r\n", status)

    def bench(self):
        self.upload("other.js")
        samples = []
        for i in range(110):
            start = time.perf_counter_ns()
            self.send()
            if i>=10:
                samples.append((time.perf_counter_ns()-start)/1000)
        self.verify(110)
        print(statistics.median(samples),sorted(samples)[94])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Symbols("bench").debug()
    else:
        unittest.main()
