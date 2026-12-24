"""Resolve the same Mach-O and Dart DWARF files as the Go fixture tests."""
import re
import struct
import unittest
import zlib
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

    def test_compressed(self):
        """Debug sections compressed the ELF way and the GNU way."""
        packed = lambda raw: b"ZLIB" + struct.pack(">Q", len(raw)) + zlib.compress(raw)
        def zstd(raw):
            blocks = [raw[i:i+(128<<10)] for i in range(0, len(raw), 128<<10)]
            head = b"\x28\xb5\x2f\xfd\xa0" + struct.pack("<I", len(raw))
            return head + b"".join((len(b)<<3 | (i == len(blocks)-1)).to_bytes(3, "little") + b for i, b in enumerate(blocks))
        fixture = FIXTURES/"dart/fixtures/dartaot-macos-arm64-dart3.10.1"
        good = (fixture/"app.debug.elf").read_bytes()
        shoff, = struct.unpack_from("<Q", good, 40)
        shstrndx, = struct.unpack_from("<H", good, 62)
        def elf(kind):
            data = bytearray(good)
            names_at, names_len = struct.unpack_from("<QQ", good, shoff + 64*shstrndx + 24)
            names = bytearray(good[names_at:names_at+names_len])
            def place(section, body):
                struct.pack_into("<QQ", data, shoff + 64*section + 24, len(data), len(body))
                data.extend(body)
            for section in range(struct.unpack_from("<H", good, 60)[0]):
                name_at, = struct.unpack_from("<I", good, shoff + 64*section)
                name = bytes(names[name_at:names.index(0, name_at)])
                if not name.startswith(b".debug_"):
                    continue
                at, length = struct.unpack_from("<QQ", good, shoff + 64*section + 24)
                raw = good[at:at+length]
                if kind == "gnu":
                    struct.pack_into("<I", data, shoff + 64*section, len(names))
                    names.extend(b".zdebug_" + name[7:] + b"\0")
                    place(section, packed(raw))
                else:
                    struct.pack_into("<Q", data, shoff + 64*section + 8, 0x800)
                    body = zstd(raw) if kind == "zstd" else zlib.compress(raw)
                    place(section, struct.pack("<IIQQ", 2 if kind == "zstd" else 1, 0, length, 1) + body)
            place(shstrndx, bytes(names))
            return bytes(data)
        for kind in ("zlib", "zstd", "gnu"):
            with self.subTest(kind=kind):
                self.start("flutter")
                self.upload(elf(kind), "app-arm64.symbols")
                self.check_stack(fixture)
        with self.subTest(kind="mach-o"):
            good = (IOS/"sample.dsym").read_bytes()
            data, at, renamed = bytearray(good), 0, 0
            while (at := good.find(b"__debug_", at)) >= 0:
                name = good[at:at+16].rstrip(b"\0")
                if good[at+16:at+23] == b"__DWARF":
                    size, offset = struct.unpack_from("<QI", good, at + 40)
                    body = packed(good[offset:offset+size])
                    data[at:at+16] = (b"__z" + name[2:])[:16].ljust(16, b"\0")
                    struct.pack_into("<QI", data, at + 40, len(body), len(data))
                    data.extend(body)
                    renamed += 1
                at += 8
            self.assertGreater(renamed, 3)
            self.start("ios")
            self.upload(bytes(data), "sample")
            self.check_stack(IOS)

    def test_malformed_elf(self):
        """A Dart symbols file no crash could be resolved with is refused, and the answer says what is wrong."""
        self.start("flutter")
        good = (FIXTURES/"dart/fixtures/dartaot-macos-arm64-dart3.10.1/app.debug.elf").read_bytes()
        shoff = struct.unpack_from("<Q", good, 40)[0]
        def put(data, off, fmt, value):
            data = bytearray(data)
            struct.pack_into(fmt, data, off, value)
            return bytes(data)
        def field(i, off, fmt, value, data=good):
            return put(data, shoff + 64 * i + off, fmt, value)
        def compressed(i, kind, body, size=None):
            off, length = struct.unpack_from("<QQ", good, shoff + 64 * i + 24)
            chdr = struct.pack("<IIQQ", kind, 0, length if size is None else size, 1)
            data = field(i, 8, "<Q", 0x800, good + chdr + body)
            data = field(i, 24, "<Q", len(good), data)
            return field(i, 32, "<Q", len(chdr) + len(body), data)
        info = struct.unpack_from("<Q", good, shoff + 64 * 14 + 24)[0]
        abbrev = struct.unpack_from("<Q", good, shoff + 64 * 13 + 24)[0]
        raw = lambda i: good[struct.unpack_from("<Q", good, shoff + 64 * i + 24)[0]:][:struct.unpack_from("<Q", good, shoff + 64 * i + 32)[0]]
        elf, dwarf, syms = "not an ELF file", "reading DWARF: ", "reading symbols: "
        damaged = dwarf + "section .debug_info: "
        whole = zlib.compress(raw(14))
        for name, data, error in [
            ("no header", good[:10], elf),
            ("cut header", good[:60], elf),
            ("section size", put(good, 58, "<H", 10), elf),
            ("name table index", put(good, 62, "<H", 40), elf),
            ("byte order", put(good, info + 4, "<H", 0x909), dwarf),
            ("DWARF version", put(good, info + 4, "<H", 7), dwarf),
            ("attribute form", put(good, abbrev + 4, "B", 0x30), dwarf),
            ("cut section", field(14, 32, "<Q", 3), dwarf),
            ("section past the end", field(14, 32, "<Q", 2**62), dwarf),
            ("no contents", field(14, 4, "<I", 8), dwarf),
            ("zlib", compressed(14, 1, whole), None),
            ("cut zlib", compressed(14, 1, whole[:40]), damaged),
            ("cut zlib checksum", compressed(14, 1, whole[:-1]), damaged),
            ("wrong zlib checksum", compressed(14, 1, whole[:-1] + bytes([whole[-1] ^ 1])), damaged),
            ("zlib shorter than declared", compressed(14, 1, whole, len(raw(14)) + 1), damaged),
            ("zlib longer than declared", compressed(14, 1, whole, len(raw(14)) - 1), damaged),
            ("zlib of an absurd size", compressed(14, 1, whole, 2**64 - 1), damaged),
            ("not deflate", compressed(14, 1, b"\x78\x9c\xff\xff"), damaged),
            ("zlib header", compressed(14, 1, b"\x78\x9d"), damaged),
            ("unknown compression", compressed(14, 3, b""), damaged),
            ("zstd magic", compressed(14, 2, b"\x00\x00\x00\x00"), damaged),
            ("zstd header", compressed(14, 2, b"\x28\xb5\x2f\xfd\x08"), damaged),
            ("no symbols", field(12, 4, "<I", 1), syms),
        ]:
            with self.subTest(name):
                if error is None:
                    self.upload(data, "app-arm64.symbols")
                    continue
                answer = self.c.call("POST", "symbols/upload", b"--test\r\nContent-Disposition: form-data; name=\"files\"; "
                                     b"filename=\"app-arm64.symbols\"\r\n\r\n" + data + b"\r\n--test--\r\n", token=self.token,
                                     status=422, headers={"Content-Type": "multipart/form-data; boundary=test"})
                refused = "app-arm64.symbols is not a valid Dart symbols file: " + error
                self.assertEqual(answer["error"][:len(refused)], refused)

    def test_cpp(self):
        """C++ functions go by the short name the Go server prints, not the linkage name."""
        self.start("ios")
        self.upload((FIXTURES/"ios/fixtures/cpp/shop.dsym").read_bytes(), "shop")
        build = "4c4c448055553144a101f12b7a1daa02"
        trace = "E: x\n" + "*** "*8 + "\nos: ios arch: arm64\n" + "\n".join(
            f"#{i:02d} {build} {at:#x} shop" for i, at in enumerate(range(0x4000, 0x40b0, 16)))
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[dict(recordedAt=iso(AT), stackTrace=trace)])]),
                    token=self.c.ingest)
        row, = self.c.call("POST", "exception-stack-traces", {**PAGE, **WINDOW}, scoped=True)["data"]
        self.assertEqual(row["stackTrace"].strip().split("\n"), ["E: x"] + [f"#{i}  {frame}" for i, frame in enumerate([
            "buy (shop.cpp:9:35)", "buy (shop.cpp)", "tax (shop.cpp:6:70)", "buy (shop.cpp:9:70)", "buy (shop.cpp:9:35)",
            "buy (shop.cpp:9:80)", "total (shop.cpp:10:36)", "entry (shop.cpp:12)", "entry (shop.cpp:12:112)",
            "entry (shop.cpp:12:71)", "main (shop.cpp:13)", "main (shop.cpp:13:47)"])])

    def test_flutter_paths(self):
        """Files of a package are named the way Dart imports them, wherever it was checked out."""
        self.start("flutter")
        fixture, = (FIXTURES/"dart/fixtures").glob("flutter-*")
        trace = (fixture/"trace.txt").read_text()
        debug = re.search("build_id: '(.+)'", trace)[1]
        self.upload((fixture/"app.darwin-arm64.symbols").read_bytes(), "app.symbols", arch="arm64", debug_id=debug)
        head = trace[:trace.index("    #00")]
        stack = head + "    #00 abs 0000 _kDartIsolateSnapshotInstructions+0x104000\n"
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[dict(recordedAt=iso(AT), stackTrace=stack)])]),
                    token=self.c.ingest)
        row, = self.c.call("POST", "exception-stack-traces", {**PAGE, **WINDOW}, scoped=True)["data"]
        self.assertIn("#0  _SemanticsSortGroup.compareTo (package:flutter/src/semantics/semantics.dart:4038:37)", row["stackTrace"])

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
