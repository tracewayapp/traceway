"""Route checks: remote SDK config, OTLP and OpAMP ingest, setup proposals, projects, uploads and operator routes."""
import gzip
from http.client import HTTPConnection
import unittest
from uuid import uuid4

from checks import MISSING, Checks

BROKEN = b'{"name":'
PROTOBUF = {"Content-Type": "application/x-protobuf"}
OVER = 10 * 1024 * 1024 + 1


class SdkConfig(Checks):
    def setUp(self):
        super().setUp()
        self.backend = self.c.project
        self.c.project = self.c.call("POST", "projects", dict(name="Browser", framework="react"),
                                     scoped=True, status=201)["id"]

    def sdk(self, method, path, body=None, *, status, **options):
        return self.ask(method, "sdk-config/" + path, body, status=status, scoped=True, **options)

    def rule(self, **fields):
        return dict(dict(name="Console", settings=dict(signals=dict(console=dict(mode="off")))), **fields)

    def agent(self):
        self.c.call("PUT", f"{self.root}/agent-access", dict(agentWriteEnabled=True))
        return self.c.call("POST", "personal-access-tokens",
                           dict(name="Agent", scope="write", expiresInDays=30), status=201)["token"]

    def test_framework(self):
        self.c.project = self.backend
        for method, path, body in (
                ("GET", "rules", None), ("POST", "rules", self.rule()), ("POST", "rules", BROKEN),
                ("PUT", "rules/reorder", dict(ids=[])), ("PUT", "rules/1", self.rule()),
                ("PUT", "rules/first", BROKEN), ("DELETE", "rules/1", None), ("DELETE", "rules/first", None),
                ("POST", "preview", {}), ("POST", "preview", BROKEN), ("GET", "captures", None),
                ("POST", "captures", {}), ("DELETE", "captures/" + MISSING, None),
                ("DELETE", "captures/first", None)):
            self.sdk(method, path, body, status=403)

    def test_rules(self):
        self.sdk("POST", "rules", BROKEN, status=400)
        self.sdk("POST", "rules", dict(name=7), status=400)
        self.sdk("POST", "rules", self.rule(enabled="yes"), status=400)
        self.sdk("POST", "rules", self.rule(name=" "), status=422)
        key = self.sdk("POST", "rules", self.rule(), status=201)["id"]
        self.sdk("PUT", "rules/reorder", BROKEN, status=400)
        self.sdk("PUT", "rules/reorder", dict(ids=["first"]), status=400)
        self.sdk("PUT", "rules/reorder", dict(ids=[]), status=422)
        self.sdk("PUT", "rules/reorder", dict(ids=[key, key]), status=422)
        for path in ("rules/first", "rules/1.5"):
            self.sdk("PUT", path, self.rule(), status=400)
        self.sdk("PUT", "rules/first", BROKEN, status=400)
        self.sdk("PUT", f"rules/{key}", BROKEN, status=400)
        self.sdk("PUT", f"rules/{key}", dict(name=7), status=400)
        self.sdk("PUT", "rules/999999", self.rule(), status=404)
        self.sdk("PUT", "rules/999999", self.rule(name=""), status=422)
        self.sdk("PUT", "rules/999999", self.rule(expectedUpdatedAt="yesterday"), status=404)
        self.sdk("PUT", f"rules/{key}", self.rule(expectedUpdatedAt="yesterday"), status=422)
        self.sdk("PUT", f"rules/{key}", self.rule(expectedUpdatedAt="2020-01-01T00:00:00Z"), status=409)
        self.sdk("DELETE", "rules/first", status=400)
        self.sdk("DELETE", "rules/999999", status=404)
        self.sdk("DELETE", f"rules/{key}", status=200)
        self.sdk("DELETE", f"rules/{key}", status=404)

    def test_agent(self):
        key = self.sdk("POST", "rules", self.rule(), status=201)["id"]
        agent = self.agent()
        self.sdk("PUT", f"rules/{key}", self.rule(), status=422, token=agent)
        self.sdk("PUT", f"rules/{key}", self.rule(expectedUpdatedAt=""), status=422, token=agent)
        self.sdk("PUT", f"rules/{key}", self.rule(expectedUpdatedAt="yesterday"), status=422, token=agent)
        self.sdk("PUT", f"rules/{key}", self.rule(name=""), status=422, token=agent)
        self.sdk("PUT", "rules/999999", self.rule(), status=404, token=agent)
        self.sdk("PUT", "rules/first", self.rule(), status=400, token=agent)
        self.sdk("PUT", f"rules/{key}", self.rule(expectedUpdatedAt="2020-01-01T00:00:00Z"), status=409, token=agent)
        stored = self.sdk("GET", "rules", status=200, token=agent)["data"][0]
        renamed = self.sdk("PUT", f"rules/{key}", self.rule(name="Quiet", expectedUpdatedAt=stored["updatedAt"]),
                           status=200, token=agent)
        self.assertEqual(renamed["name"], "Quiet")
        self.sdk("DELETE", "rules/first", status=400, token=agent)
        self.sdk("DELETE", "rules/999999", status=404, token=agent)

    def test_preview(self):
        self.sdk("POST", "preview", BROKEN, status=400)
        self.sdk("POST", "preview", dict(attributes=dict(count=1)), status=400)
        self.sdk("POST", "preview", dict(attributes=[]), status=400)
        self.sdk("POST", "preview", dict(instanceUid=7), status=400)
        self.sdk("POST", "preview", dict(instanceUid="first"), status=422)
        self.sdk("POST", "preview", dict(instanceUid=MISSING), status=200)
        self.sdk("POST", "preview", {}, status=200)

    def test_captures(self):
        target = dict(kind="user", value="ada")
        def capture(status, **fields):
            return self.sdk("POST", "captures", dict(dict(target=target, durationMinutes=10), **fields), status=status)
        self.sdk("POST", "captures", BROKEN, status=400)
        capture(400, durationMinutes="ten")
        capture(400, durationMinutes=1.5)
        capture(400, lookbackSeconds="all")
        capture(400, replay="yes")
        capture(400, target="ada")
        for wrong in ({}, dict(kind="user"), dict(kind="user", value=" "), dict(kind="device", value="ada"),
                      dict(kind="attribute", value="ada"), dict(kind="attribute", key="k" * 129, value="ada"),
                      dict(kind="user", value="a" * 257)):
            capture(422, target=wrong)
        self.sdk("POST", "captures", dict(durationMinutes=0), status=422)
        for minutes in (0, -1, 1441):
            capture(422, durationMinutes=minutes)
        for seconds in (-1, 86401):
            capture(422, lookbackSeconds=seconds)
        capture(422, durationMinutes=0, lookbackSeconds=-1)
        first = capture(201, lookbackSeconds=0, replay=False)["id"]
        for _ in range(19):
            capture(201)
        capture(422)
        self.sdk("DELETE", "captures/first", status=400)
        self.sdk("DELETE", "captures/" + MISSING, status=200)
        self.sdk("DELETE", "captures/" + first, status=200)
        self.sdk("DELETE", "captures/" + first, status=200)
        capture(201)


class Ingest(Checks):
    def send(self, path, body, *, status, **headers):
        return self.ask("POST", "otel/" + path, body, status=status, token=headers.pop("token", self.c.ingest),
                        headers=headers)

    def test_otlp(self):
        packed = gzip.compress(bytes(OVER))
        for path in ("v1/traces", "v1/metrics", "v1development/profiles"):
            self.send(path, BROKEN, status=400)
            self.send(path, b'{"resourceSpans":7,"resourceMetrics":7,"resourceProfiles":7}', status=400)
            self.send(path, b"\xff\xff\xff", status=400, **PROTOBUF)
            self.send(path, b"plain", status=400, **{"Content-Encoding": "gzip"})
            self.send(path, packed, status=413, **{"Content-Encoding": "gzip"})
            self.send(path, packed, status=413, **PROTOBUF, **{"Content-Encoding": "gzip"})
            self.send(path, b" " * OVER, status=413)

    def test_profiles(self):
        sample = b"\x0a\x06\x12\x04\x12\x02\x0a\x00"
        self.send("v1development/profiles", sample, status=200, **PROTOBUF)
        self.send("v1development/profiles", b'{"resourceProfiles":[{"scopeProfiles":[{"profiles":[{"sample":'
                  b'[{"stackIndex":9}]}]}]}]}', status=200)

    def test_opamp(self):
        uid = uuid4().bytes
        bare = bytes([10, 16]) + uid
        self.send("v1/opamp", bare, status=403, **PROTOBUF)
        self.send("v1/opamp", b"\xff", status=403, **PROTOBUF)
        self.send("v1/opamp", bare, status=415)
        web = self.c.call("POST", "projects", dict(name="Browser", framework="react"), scoped=True, status=201)["token"]
        self.send("v1/opamp", bare, status=200, token=web, **PROTOBUF)
        slow = HTTPConnection("127.0.0.1", self.c.conn.port, timeout=20)
        self.addCleanup(slow.close)
        slow.request("POST", "/api/otel/v1/opamp", bare[:4],
                     {"Content-Length": str(len(bare)), "Authorization": "Bearer " + web, **PROTOBUF})
        answer = slow.getresponse()
        answer.read()
        self.assertEqual(answer.status, 408)


class Setup(Checks):
    def issue(self, status=201, **options):
        return self.ask("POST", "setup-tokens", dict(organizationId=self.org), status=status, **options)

    def drafts(self, status=200, **options):
        return self.ask("GET", f"setup/drafts?organizationId={self.org}", status=status, **options)

    def test_tokens(self):
        self.ask("POST", "setup-tokens", BROKEN, status=400)
        self.ask("POST", "setup-tokens", {}, status=400)
        self.ask("POST", "setup-tokens", dict(organizationId="first"), status=400)
        self.ask("POST", "setup-tokens", dict(organizationId=999999), status=404)
        self.issue(404, token=self.outsider()["token"])
        self.issue(403, token=self.member("readonly"))
        self.issue(201, token=self.member("user", "user@example.com"))

    def test_plan(self):
        token = self.issue()["token"]
        self.ask("PUT", "setup/plan", BROKEN, status=400, token=token)
        self.ask("PUT", "setup/plan", dict(projects="Orders"), status=400, token=token)
        self.ask("PUT", "setup/plan", dict(projects=[dict(name=7)]), status=400, token=token)
        self.ask("PUT", "setup/plan", b"", status=400, token=token)
        self.ask("PUT", "setup/plan", {}, status=422, token=token)

    def test_drafts(self):
        token = self.issue()["token"]
        readonly, outsider = self.member("readonly"), self.outsider()["token"]
        self.drafts(403, token=readonly)
        self.drafts(404, token=outsider)
        self.ask("GET", "setup/drafts?organizationId=999999", status=404)
        self.ask("GET", "setup/drafts", status=400)
        self.assertEqual(self.drafts(), dict(draft=None))
        self.ask("PUT", "setup/plan", dict(projects=[dict(name="Orders", framework="ios")]), status=200, token=token)
        path = "setup/drafts/" + self.drafts()["draft"]["id"]
        for action in ("approve", "reject"):
            self.ask("POST", f"{path}/{action}", {}, status=403, token=readonly)
            self.ask("POST", f"{path}/{action}", {}, status=404, token=outsider)
            self.ask("POST", f"setup/drafts/{MISSING}/{action}", {}, status=404)
            self.ask("POST", f"setup/drafts/{MISSING}/{action}", {}, status=404, token=outsider)
        self.ask("POST", path + "/approve", {}, status=422)
        self.ask("POST", path + "/approve", BROKEN, status=422)
        self.assertEqual(self.drafts()["draft"]["status"], "pending")
        self.ask("POST", path + "/reject", dict(reason="x" * 501), status=422)
        self.ask("POST", path + "/reject", dict(reason=" " + "é" * 500 + " "), status=200)
        self.assertEqual(self.drafts()["draft"]["rejectReason"], "é" * 500)
        for action in ("approve", "reject"):
            self.ask("POST", f"{path}/{action}", dict(reason="x" * 501), status=409)
            self.ask("POST", f"{path}/{action}", {}, status=403, token=readonly)
        self.ask("PUT", "setup/plan", dict(projects=[dict(name="Mobile", framework="ios")]), status=200, token=token)
        path = "setup/drafts/" + self.drafts()["draft"]["id"]
        self.ask("POST", path + "/reject", BROKEN, status=400)
        self.ask("POST", path + "/reject", {}, status=200)
        self.ask("POST", path + "/reject", {}, status=409)


class Projects(Checks):
    def test_bodies(self):
        self.ask("POST", "projects", BROKEN, status=400, scoped=True)
        self.ask("POST", "projects", dict(name="Shop"), status=400, scoped=True)
        self.ask("POST", "projects", dict(name=7, framework="react"), status=400, scoped=True)
        self.ask("POST", "projects", dict(name="Shop", framework="react", organizationId="first"),
                 status=400, scoped=True)
        for method in ("PUT", "DELETE"):
            self.ask(method, "projects", BROKEN, status=400, scoped=True)
            self.ask(method, "projects", {}, status=400, scoped=True)
            self.ask(method, "projects", dict(name=7, framework="react"), status=400, scoped=True)
            self.ask(method, "projects", status=400, scoped=True)
        self.ask("PUT", "projects", dict(name="Orders"), status=400, scoped=True)
        self.ask("PUT", "projects", dict(framework="react"), status=400, scoped=True)
        self.ask("PUT", "projects", dict(name="Orders", framework="react", healthcheckPaths="/up"),
                 status=400, scoped=True)
        self.assertEqual([p["name"] for p in self.c.call("GET", "projects")], ["Orders"])

    def test_batch(self):
        projects = [dict(name="Mobile", framework="ios")]
        def batch(status, body=None, **options):
            body = dict(organizationId=self.org, projects=projects) if body is None else body
            return self.ask("POST", "projects/batch", body, status=status, **options)
        batch(400, BROKEN)
        batch(400, {})
        batch(400, dict(projects=projects))
        batch(400, dict(organizationId=self.org))
        batch(404, dict(organizationId=0, projects=projects))
        batch(400, dict(organizationId="first", projects=projects))
        batch(400, dict(organizationId=self.org, projects="Mobile"))
        batch(404, dict(organizationId=999999, projects=projects))
        batch(404, dict(organizationId=999999, projects=[]))
        batch(404, token=self.outsider()["token"])
        batch(403, token=self.member("readonly"))
        batch(422, dict(organizationId=self.org, projects=[]))
        batch(201, token=self.member("user", "user@example.com"))


class Operators(Checks):
    settings = dict(SYNTHETICS_RUNNER_SECRET="runner-secret-for-the-checks", SYNTHETICS_BROWSER_MODE="remote",
                    HEALTH_DEEP_TOKEN="test-operator-key")

    def test_runner(self):
        headers = {"X-Traceway-Runner-Name": "runner-1", "X-Traceway-Runner-Version": "test"}
        for body in (BROKEN, b'{"maxJobs":"one"}', b"7", b"[]"):
            self.ask("POST", "runners/poll", body, status=400, token=self.settings["SYNTHETICS_RUNNER_SECRET"],
                     headers=headers)

    def test_health(self):
        answer = self.ask("GET", "health/deep", status=200, token="test-operator-key")
        self.assertEqual((answer["telemetryBackend"], answer["chReachable"]), ("sqlite", False))

    def test_source_maps(self):
        token = self.c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]
        form = {"Content-Type": "multipart/form-data; boundary=test"}
        def part(name, extra=""):
            return f'--test\r\nContent-Disposition: form-data; name="{name}"{extra}\r\n\r\nvalue\r\n'
        def upload(body, status, headers=form):
            return self.ask("POST", "sourcemaps/upload", body.encode(), status=status, token=token, headers=headers)
        upload(part("version") + "--test--\r\n", 400)
        upload(part("file", '; filename="app.js.map"') + "--test--\r\n", 400)
        upload(part("files") + "--test--\r\n", 400)
        upload("--test--\r\n", 400)
        upload("", 400)
        upload("{}", 400, None)
        upload(part("files", '; filename="notes.txt"') + "--test--\r\n", 200)


if __name__ == "__main__":
    unittest.main()
