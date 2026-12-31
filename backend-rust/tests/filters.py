"""The filter bar: operators and repeated conditions on built-in fields, suggestions, and saved filters."""
import json
import unittest
from urllib.parse import urlencode
from uuid import UUID

import accounts
from server import AT, PAGE, REGISTRATION, SQLITE_TELEMETRY, WINDOW, fresh, iso

ODD = 'odd."key[0]'
SERVICES = ["worker", "payments", "payments-api", "api"]


def attributes(values):
    return [dict(key=key, value=dict(stringValue=value)) for key, value in values.items()]


def trace(n):
    return f"{n + 1:032x}"


def records(service, *items, scope="", **resource):
    """Records of (seconds, severity, body, trace, attributes)."""
    return dict(resourceLogs=[dict(
        resource=dict(attributes=attributes({"service.name": service, **resource})),
        scopeLogs=[dict(scope=dict(name=scope, attributes=attributes(dict(tier="one", city="Zürich"))), logRecords=[
            dict(timeUnixNano=str((AT + at) * 10**9), severityNumber=severity, body=dict(stringValue=body),
                 traceId=trace(n), spanId=trace(n)[16:], attributes=attributes(extra))
            for at, severity, body, n, extra in items])])])


def spans(service, *items):
    """Spans of (trace, kind, status, name, attributes)."""
    return dict(resourceSpans=[dict(resource=dict(attributes=attributes({"service.name": service})), scopeSpans=[dict(spans=[
        dict(traceId=trace(n), spanId=trace(n)[16:], kind=kind, name=name, status=dict(code=status),
             startTimeUnixNano=str(AT * 10**9), endTimeUnixNano=str(AT * 10**9 + 10**6), attributes=attributes(extra))
        for n, kind, status, name, extra in items])])])


class Filtered(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.bundle = self.c.register()

    def send(self, signal, data, token=None):
        self.c.call("POST", "otel/v1/" + signal, data, token=token or self.c.ingest)

    def ask(self, path, code=200, **options):
        found = self.c.call("POST", path, {**WINDOW, **PAGE, **options}, scoped=True, status=code)
        if "data" in found:
            found["data"] = found["data"] or []
        return found

    def suggest(self, path, code=200, options=None, **suggest):
        # The dashboard asks for one row: what is suggested must not depend on the page.
        found = self.ask(path, code, suggest=suggest, **{"pagination": dict(page=1, pageSize=1), **(options or {})})
        if code != 200:
            return found["error"]
        self.assertEqual(list(found), ["suggestions"])
        return found["suggestions"]


class Logs(Filtered):
    def services(self, **options):
        """The services of the records found, which the histogram and the suggestions agree on."""
        found = self.ask("logs", **options)
        names = sorted(row["serviceName"] for row in found["data"])
        self.assertEqual(found["pagination"]["total"], len(names))
        self.assertEqual(self.ask("logs/histogram", **options)["total"], len(names))
        self.assertEqual(self.suggest("logs", options=options, field="serviceName"), sorted(set(names)))
        return names

    def test_operators(self):
        for n, name in enumerate(SERVICES):
            self.send("logs", records(name, (n, 17, "a 100% " + name, n, {}), scope=name))
        for operator, value, want in [
            ("", "payments", ["payments"]), ("=", "payments", ["payments"]),
            ("!=", "payments", ["api", "payments-api", "worker"]),
            ("~=", "PAY", ["payments", "payments-api"]), ("!~=", "PAY", ["api", "worker"]),
            ("!~=", "%_", sorted(SERVICES)), ("~=", "%", []),
        ]:
            with self.subTest(operator=operator, value=value):
                self.assertEqual(self.services(serviceName=value, serviceOp=operator), want)
                self.assertEqual(self.services(scopeName=value, scopeOp=operator), want)
        self.assertEqual(self.services(scopeName="pay", scopeOp="!~=", spanId=trace(0)[16:], spanIdOp="!="), ["api"])
        self.assertEqual(self.services(traceId=trace(0).upper(), traceIdOp="!=", body="a 100% api", bodyOp="!="),
                         ["payments", "payments-api"])
        # Another trace is no reason to leave out the one that is searched for.
        self.assertEqual(self.services(traceId=trace(0), traceIdOp="!=", search=trace(3), searchType="trace"), ["api"])
        self.assertEqual(self.services(traceId=trace(0), traceIdOp="!=", search=trace(0), searchType="trace"), [])

    def test_repeated_fields(self):
        for n, name in enumerate(SERVICES):
            self.send("logs", records(name, (n, 17, name, n, {}), scope=name))

        def found(*filters, **options):
            return self.services(fieldFilters=[dict(field=f, op=o, value=v) for f, o, v in filters], **options)
        self.assertEqual(found(("serviceName", "!=", "worker"), ("serviceName", "!=", "api")), ["payments", "payments-api"])
        self.assertEqual(found(("serviceName", "~=", "PAY"), ("serviceName", "!~=", "api")), ["payments"])
        self.assertEqual(found(("serviceName", "", "api"), ("serviceName", "=", "worker")), [])
        self.assertEqual(found(("serviceName", "!=", "worker"), serviceName="api", serviceOp="!="), ["payments", "payments-api"])
        self.assertEqual(found(("scopeName", "!=", "api"), ("traceId", "!=", str(UUID(trace(0)))),
                               ("spanId", "!=", trace(1)[16:]), ("body", "!=", "none")), ["payments-api"])
        one = dict(field="serviceName", op="!=", value="x")
        self.assertEqual(self.ask("logs", fieldFilters=[one] * 20)["pagination"]["total"], 4)
        self.assertIn("at most 20", self.ask("logs", 422, fieldFilters=[one] * 21)["error"])

    def test_refused(self):
        for options in [
            dict(serviceName="api", serviceOp="?="), dict(serviceOp="!="), dict(serviceOp="="),
            dict(spanId="abc", spanIdOp="~="), dict(body="abc", bodyOp="!~="), dict(traceId=trace(0), traceIdOp="~="),
            dict(traceId="nope", traceIdOp="!="), dict(traceId=trace(0), traceIdOp="!=", wholeTrace=True),
            *(dict(fieldFilters=[dict(field=f, op=o, value=v)]) for f, o, v in [
                ("project_id", "=", "x"), ("minSeverity", "=", "9"), ("serviceName", "!=", ""), ("serviceName", "", ""),
                ("spanId", "~=", "ab"), ("traceId", "!=", "nope")]),
        ]:
            for path in ("logs", "logs/histogram"):
                with self.subTest(path=path, options=options):
                    self.ask(path, 400, **options)

    def test_long_searches_need_a_value(self):
        """A condition that only leaves records out does not make a search of a week's bodies quick."""
        week = dict(fromDate=iso(AT - 6 * 86400), search="order")
        for options in [dict(), dict(serviceName="api", serviceOp="!="), dict(serviceName="api", serviceOp="~="),
                        dict(fieldFilters=[dict(field="serviceName", op="!=", value="api")])]:
            self.ask("logs", 422, **week, **options)
        for options in [dict(serviceName="api"), dict(serviceName="api", serviceOp="="), dict(minSeverity=9),
                        dict(fieldFilters=[dict(field="serviceName", op="=", value="api")])]:
            self.ask("logs", **week, **options)

    def test_suggestions(self):
        def city(name):
            return {"city.id": name, "empty": ""}
        self.send("logs", records("checkout", (0, 17, "a", 0, city("Berlin")), (1, 9, "b", 0, city("Bern")),
                                  (2, 17, "c", 1, city("Berlin")), (3, 17, "d", 1, city("Boston")),
                                  (-7200, 17, "e", 2, city("Beirut")), (4, 17, "f", 2, {ODD: "100%_sure", "long": "x" * 257}),
                                  scope="cart", env="test"))
        other = self.c.call("POST", "projects", dict(name="Other", framework="opentelemetry"), status=201, scoped=True)
        self.send("logs", records("foreign", (0, 17, "a", 3, city("Beijing"))), other["token"])
        errors = dict(minSeverity=17)

        def suggest(**asked):
            return self.suggest("logs", options=errors, **asked)
        self.assertEqual(suggest(), ["log.city.id", "log.empty", "log.long", f"log.{ODD}", "resource.env",
                                     "resource.service.name", "scope.city", "scope.tier"])
        self.assertEqual(suggest(search="SERV"), ["resource.service.name"])
        self.assertEqual(suggest(key="log.city.id"), ["Berlin", "Boston"])
        self.assertEqual(suggest(key="log.city.id", search="BE"), ["Berlin"])
        self.assertEqual(self.suggest("logs", key="log.city.id", search="be"), ["Bern", "Berlin"])
        self.assertEqual(suggest(key="log." + ODD, search="%_"), ["100%_sure"])
        self.assertEqual(suggest(key="resource.env"), ["test"])
        # SQLite only knows the case of ASCII letters.
        self.assertEqual(suggest(key="scope.city", search="ZÜR"), [] if SQLITE_TELEMETRY else ["Zürich"])
        self.assertEqual(suggest(key="scope.tier"), ["one"])
        for nothing in ("log.empty", "log.long", "log.env", "resource.city.id"):
            self.assertEqual(suggest(key=nothing), [], nothing)
        self.assertEqual(suggest(field="serviceName"), ["checkout"])
        self.assertEqual(suggest(field="scopeName"), ["cart"])
        self.assertEqual(suggest(field="traceId"), [trace(n) for n in range(3)])
        self.assertEqual(suggest(field="spanId", search=trace(1)[-4:]), [trace(1)[16:]])
        chosen = dict(errors, attributeFilters=[dict(scope="log", key="city.id", value="Berlin", exclude=True)])
        self.assertEqual(self.suggest("logs", options=chosen, key="log.city.id"), ["Boston"])

    def test_suggestions_are_checked(self):
        for asked in [dict(field="body"), dict(field="project_id"), dict(key="city"), dict(key="log."),
                      dict(field="serviceName", key="log.city")]:
            self.assertIn("unavailable", self.suggest("logs", 422, **asked), asked)
        for asked in [dict(key="log." + "k" * 509), dict(field="f" * 65), dict(search="s" * 1025)]:
            self.assertIn("Invalid suggestion", self.suggest("logs", 422, **asked))
        for range_ in [dict(fromDate=iso(AT - 91 * 86400)), dict(fromDate=WINDOW["toDate"]), dict(fromDate=None)]:
            self.assertIn("90 days", self.suggest("logs", 422, options=range_))
        self.suggest("logs", options=dict(fromDate=iso(AT - 89 * 86400)))
        self.suggest("logs", 400, options=dict(serviceOp="!="))

    def test_the_best_match_is_kept(self):
        self.send("logs", records("s", *((n, 9, "a", 0, dict(id=f"a{n:02}-order")) for n in range(45)),
                                  (50, 9, "a", 0, dict(id="order"))))
        self.assertEqual(self.suggest("logs", key="log.id"), [f"a{n:02}-order" for n in range(40)])
        found = self.suggest("logs", key="log.id", search="Order")
        self.assertEqual((len(found), found[0]), (40, "order"))

    def test_organization(self):
        api = self.c.call("POST", "projects", dict(name="API", framework="opentelemetry"), status=201, scoped=True)
        self.send("logs", records("web", (0, 9, "clicked", 0, {})))
        self.send("logs", records("api", (0, 17, "refused", 1, {})), api["token"])
        path = f"organizations/{self.bundle['organizations'][0]['id']}/overview/logs"
        row, = self.ask(path, serviceName="ap", serviceOp="!~=")["data"]
        self.assertEqual(row["body"], "clicked")
        self.assertEqual(self.suggest(path, field="serviceName"), ["api", "web"])
        self.assertEqual(self.suggest(path, options=dict(projectIds=[self.c.project]), field="serviceName"), ["web"])
        self.suggest(path, 422, options=dict(projectIds=[str(UUID(int=1))]), field="serviceName")
        self.suggest(path, 422, field="body")


class Spans(Filtered):
    def setUp(self):
        super().setUp()
        self.send("traces", spans("api", (0, 2, 0, "GET /users", {"db.name": "shop", ODD: "a"}), (1, 3, 2, "SELECT", {"db.name": "users"})))
        self.send("traces", spans("worker", (2, 5, 1, "job", {"queue": "mail"})))

    def names(self, **options):
        found = self.ask("spans/search", **options)
        self.assertEqual(found["pagination"]["total"], len(found["data"]))
        chart = self.ask("spans/distribution", **options)
        self.assertEqual(sum(each["count"] for each in chart["bins"]), len(found["data"]))
        return sorted(row["name"] for row in found["data"])

    def test_operators(self):
        everything = ["GET /users", "SELECT", "job"]
        self.assertEqual(self.names(), everything)
        for options, want in [
            (dict(serviceName="api", serviceOp="!="), ["job"]), (dict(serviceName="OR", serviceOp="~="), ["job"]),
            (dict(serviceName="OR", serviceOp="!~="), everything[:2]), (dict(kind=2, kindOp="!="), everything[1:]),
            (dict(status=2, statusOp="!="), ["GET /users", "job"]), (dict(status=0, statusOp="="), ["GET /users"]),
            (dict(traceId=trace(0).upper(), traceIdOp="!="), everything[1:]), (dict(kind=2, kindOp="="), everything[:1]),
        ]:
            with self.subTest(options=options):
                self.assertEqual(self.names(**options), want)

    def test_repeated_fields(self):
        def found(*filters, **options):
            return self.names(fieldFilters=[dict(field=f, op=o, value=v) for f, o, v in filters], **options)
        self.assertEqual(found(("serviceName", "!=", "x"), ("kind", "!=", "2"), ("kind", "!=", "5"), ("status", "", "2"),
                               ("traceId", "=", str(UUID(trace(1)))), serviceName="worker", serviceOp="!="), ["SELECT"])
        self.assertEqual(found(("serviceName", "=", "worker"), serviceName="api"), [])
        self.assertEqual(found(("traceId", "!=", trace(0)), ("traceId", "!=", trace(1))), ["job"])
        one = dict(field="kind", op="!=", value="1")
        self.assertEqual(len(self.names(fieldFilters=[one] * 20)), 3)
        self.ask("spans/search", 422, fieldFilters=[one] * 21)

    def test_refused(self):
        for options in [
            dict(serviceOp="!="), dict(kindOp="!="), dict(statusOp="="), dict(kind=2, kindOp="~="),
            dict(traceId=trace(0), traceIdOp="!~="), dict(traceId="nope", traceIdOp="!="), dict(kind=9, kindOp="!="),
            *(dict(fieldFilters=[dict(field=f, op=o, value=v)]) for f, o, v in [
                ("project_id", "=", "x"), ("service", "=", "x"), ("kind", "!=", "9"), ("status", "=", "error"),
                ("status", "=", "3"), ("kind", "~=", "2"), ("serviceName", "!=", ""), ("traceId", "=", "abc")]),
        ]:
            for path in ("spans/search", "spans/series"):
                with self.subTest(path=path, options=options):
                    self.ask(path, 422, **options)

    def test_suggestions(self):
        path = "spans/search"
        self.assertEqual(self.suggest(path), ["db.name", ODD, "queue"])
        self.assertEqual(self.suggest(path, key="db.name"), ["shop", "users"])
        self.assertEqual(self.suggest(path, key=ODD), ["a"])
        self.assertEqual(self.suggest(path, field="service"), ["api", "worker"])
        self.assertEqual(self.suggest(path, field="traceId"), [trace(n) for n in range(3)])
        self.assertEqual(self.suggest(path, options=dict(serviceName="api", serviceOp="!=")), ["queue"])
        self.assertEqual(self.suggest(path, options=dict(name="no such operation")), [])
        for asked in (dict(field="kind"), dict(field="serviceName"), dict(field="service", key="db.name")):
            self.suggest(path, 422, **asked)
        self.suggest(path, 422, options=dict(fromDate=iso(AT - 40 * 86400)))


class Sessions(Filtered):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register(framework="react")

    def test_suggestions(self):
        def start(n, **extra):
            return dict(eventName="session.start", timeUnixNano=str((AT + n) * 10**9), severityNumber=9,
                        attributes=attributes({"session.id": str(UUID(int=n + 1)), **extra}))
        rows = [start(0, **{"user.id": "u1", ODD: "100%_sure"}), start(1, **{"user.id": "u2", ODD: "no"})]
        self.send("logs", dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=rows)])]))
        first = dict(attributeFilters=[dict(key="user.id", value="u1")])
        self.assertEqual(self.suggest("sessions", key="user.id"), ["u1", "u2"])
        self.assertEqual(self.suggest("sessions", options=first, key=ODD, search="%_"), ["100%_sure"])
        self.assertEqual(self.suggest("sessions", options=dict(search="u2"), key=ODD), ["no"])
        self.assertLessEqual({"user.id", ODD}, set(self.suggest("sessions")))
        self.assertEqual(self.suggest("sessions", options=dict(triggerId="none"), key="user.id"), [])
        self.suggest("sessions", 422, field="serviceName")
        # A rule without triggers has recorded nothing.
        rule = self.c.call("POST", "sdk-config/rules", dict(name="Rule", enabled=True, conditions={}, settings={}),
                           scoped=True, status=201)["id"]
        self.assertEqual(self.suggest("sessions", options=dict(ruleId=rule)), [])


class Endpoints(Filtered):
    def test_suggestions(self):
        def request(n, route, **extra):
            return (n, 2, 0, "request", {"http.request.method": "GET", "http.route": route, **extra})
        self.send("traces", spans("api", request(0, "/shop", **{"user.id": "u1", ODD: "100%_sure"}),
                                  request(1, "/shop", **{"user.id": "u2"}), request(2, "/other", **{"user.id": "u3"})))
        path = "endpoints/endpoint?endpoint=GET%20%2Fshop"
        self.assertEqual(self.suggest(path, key="user.id"), ["u1", "u2"])
        self.assertLessEqual({"user.id", ODD}, set(self.suggest(path)))
        first = dict(attributeFilters=[dict(key="user.id", value="u1")])
        self.assertEqual(self.suggest(path, options=first, key=ODD, search="%_"), ["100%_sure"])
        self.assertEqual(self.suggest(path, options=dict(search="u2"), key="user.id"), ["u2"])
        self.assertEqual(self.suggest("endpoints/endpoint?endpoint=other", key="user.id"), [])
        self.suggest(path, 422, field="serviceName")
        self.suggest("endpoints/endpoint", 400)


class Saved(Filtered):
    link, receiver = accounts.Accounts.link, accounts.Accounts.receiver
    PAGES = {
        "ai-traces": ["text", "rootFilter"], "ai-conversations": ["text", "flagged", "model", "tool", "userId"],
        "ai-users": ["text"], "dashboards": ["release", "os", "country", "server"],
        "endpoints": ["text", "methodFilter", "rootFilter"], "endpoint-traces": ["text", "@"],
        "issues": ["text", "searchType"], "monitors": ["text", "type"], "monitor-results": ["result"],
        "post-mortems": ["text", "tags"], "notification-history": ["text"], "on-call-pages": ["status"],
        "profiles": ["text"], "profile-labels": ["@"], "sessions": ["text", "ruleId", "triggerId", "@"],
        "slos": ["text", "kind"], "tasks": ["text", "rootFilter"], "visitor-paths": ["@"],
    }

    def setUp(self):
        accounts.Accounts.setUp(self)

    def save(self, status=201, token=None, **body):
        return self.c.call("POST", "saved-filters", dict(dict(page="logs", name="Errors", query="minSeverity=17"), **body),
                           scoped=True, status=status, token=token)

    def join(self, email, role):
        """The session of a new member."""
        root = f"organizations/{self.bundle['organizations'][0]['id']}/invitations"
        self.c.call("POST", root, dict(email=email, role=role), status=201)
        link = self.link("accept-invitation")
        return self.c.call("POST", f"invitations/{link}/accept", dict(name="Jo", password=REGISTRATION["password"]),
                           status=201)["token"]

    def test_visibility(self):
        call = self.c.call
        mine = dict(visibility="personal", ownerId=12345, query="service=private")
        shared = self.save()
        self.assertIsNone(shared["ownerId"])
        own = self.save(**mine)
        self.assertEqual((own["ownerId"], own["createdBy"]), (self.bundle["user"]["id"],) * 2)
        self.save(422, **mine)
        self.save(422, visibility="shared", name="errors")
        self.save(422, **dict(mine, visibility="public", name="Other"))
        path = "saved-filters/{}".format
        call("PUT", path(own["id"]), dict(visibility="shared"), scoped=True, status=422)
        members = [self.join("other@example.com", "user"), self.join("reader@example.com", "readonly")]
        for token in members:
            row, = call("GET", "saved-filters?page=logs", scoped=True, token=token)["data"]
            self.assertEqual((row["id"], row["ownerId"]), (shared["id"], None))
            call("PUT", path(own["id"]), dict(name="Seen"), scoped=True, token=token, status=404)
            call("DELETE", path(own["id"]), scoped=True, token=token, status=404)
            theirs = self.save(token=token, **mine)
            changed = call("PUT", path(theirs["id"]), dict(name="My view", query="service=other"), scoped=True, token=token)
            self.assertEqual((changed["query"], changed["ownerId"]), ("service=other", theirs["createdBy"]))
            call("DELETE", path(theirs["id"]), scoped=True, token=token)
        member, reader = members
        self.save(403, token=reader, name="Other")
        call("PUT", path(shared["id"]), dict(name="Other"), scoped=True, token=reader, status=403)
        call("DELETE", path(shared["id"]), scoped=True, token=reader, status=403)
        other = call("POST", "projects", dict(name="Other", framework="opentelemetry"), status=201, scoped=True)
        call("DELETE", f"{path(own['id'])}?projectId={other['id']}", status=404)
        # A shared filter and one's own may have the same name.
        call("PUT", path(shared["id"]), dict(name="Team"), scoped=True, token=member)
        call("PUT", path(own["id"]), dict(name="Team"), scoped=True)
        rows = call("GET", "saved-filters?page=logs", scoped=True)["data"]
        self.assertEqual([(r["name"], r["id"]) for r in rows], [("Team", shared["id"]), ("Team", own["id"])])
        call("DELETE", path(shared["id"]), scoped=True, token=member)
        row, = call("GET", "saved-filters?page=logs", scoped=True)["data"]
        self.assertEqual(row["query"], "service=private")

    def test_each_group_has_its_limit(self):
        for n in range(100):
            self.save(name=f"f{n}", visibility="personal")
        self.save(422, name="more", visibility="personal")
        self.save(name="f1")

    def test_queries(self):
        operators = "service=api&serviceOp=%21%3D&traceIdOp=%21%3D&field=serviceName%21%3Dweb&field=serviceName%21~%3Da"
        for page, more in [("logs", "scopeName=a&scopeOp=~%3D&body=b&bodyOp=%21%3D&spanId=c&spanIdOp=%21%3D"),
                           ("spans", "kind=2&kindOp=%21%3D&status=1&statusOp=%21%3D")]:
            saved = self.save(page=page, name="Operators", query=f"{more}&{operators}&attr=log.region%3Deu&filterOrder=attr0%2Cservice")
            kept = set(saved["query"].split("&"))
            self.assertEqual(kept, {*more.split("&"), *operators.split("&"), "attr=log.region%3Deu", "filterOrder=attr0%2Cservice"})
            self.save(422, page=page, name="Order", query="filterOrder=attr0%2Cservice")
        self.assertNotIn("kindOp", self.save(name="Foreign", query="service=a&kindOp=%3D")["query"])

    def test_pages_of_chips(self):
        for page, fields in self.PAGES.items():
            chips = []
            for field in fields:
                chip = dict(kind="text" if field == "text" else "field", key=field, value="abc")
                if field == "@":
                    chip = dict(kind="attr", key="client.id", value="abc", op="!=")
                chips.append(json.dumps(chip, separators=(",", ":")))
            with self.subTest(page=page):
                query = urlencode([("projectId", "other"), ("preset", "1h"), *(("chip", chip) for chip in chips)])
                saved = self.save(page=page, visibility="personal", query=query)
                self.assertEqual(saved["query"], urlencode([("chip", chip) for chip in chips]))
                row, = self.c.call("GET", "saved-filters?page=" + page, scoped=True)["data"]
                self.assertEqual(row["id"], saved["id"])
        self.save(422, page="not-a-page")
        self.c.call("GET", "saved-filters?page=not-a-page", scoped=True, status=400)

    def test_chips_are_checked(self):
        def chips(page, *chips, status=422):
            query = urlencode([("chip", chip if isinstance(chip, str) else json.dumps(chip)) for chip in chips])
            return self.save(status, page=page, name="Chips", query=query)
        text, field = dict(kind="text", key="text", value="x"), dict(kind="field", key="searchType", value="all")
        attribute = dict(kind="attr", key="city", op="=", value="Bern")
        for page, bad in [
            ("visitor-paths", ""), ("visitor-paths", "null"), ("visitor-paths", "[]"), ("visitor-paths", text),
            ("issues", attribute), ("issues", dict(field, key="projectId")), ("issues", dict(field, key="text")),
            ("issues", dict(text, key="searchType")), ("issues", dict(text, op="=")), ("issues", dict(text, value=" ")),
            ("issues", dict(field, kind="other")), ("visitor-paths", dict(attribute, op="bad")),
            ("visitor-paths", dict(attribute, op="")), ("visitor-paths", dict(attribute, key=" ")),
            ("visitor-paths", dict(attribute, op="?=")), ("sessions", dict(kind="field", key="@", value="x")),
        ]:
            with self.subTest(page=page, chip=bad):
                chips(page, bad)
        chips("issues", text, text)
        self.save(422, page="issues", name="None", query="search=a")
        # One attribute can have several conditions, also one named like a field.
        kept = [attribute, dict(attribute, op="!=", value="Rome"), dict(kind="attr", key="text", op="?=", value=""), text]
        chips("sessions", *kept, status=201)


if __name__ == "__main__":
    unittest.main()
