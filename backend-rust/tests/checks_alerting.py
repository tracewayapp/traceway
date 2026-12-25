"""What rules, channels, notification history, SLOs and saved filters answer to requests they refuse."""
import unittest

from checks import Checks
from server import AT, PAGE, WINDOW, iso

BROKEN = b"{"
LONG = "n" * 201
WEBHOOK = dict(name="Sink", channelType="webhook", config=dict(url="http://127.0.0.1:1/"))
SLO = dict(name="API", windowDays=7, sliKind="endpoint", sliConfig=dict(good="availability"), targetPercent=95)
METRIC = dict(metricName="temp", aggregation="avg", operator="lt", threshold=42)


class Alerting(Checks):
    def add(self, path, body):
        return self.c.call("POST", path, body, scoped=True, status=201)["id"]

    def refuse(self, family, row, body, status=422):
        """The create route and the update route share their validation."""
        self.ask("POST", family, body, status=status, scoped=True)
        self.ask("PUT", f"{family}/{row}", body, status=status, scoped=True)

    def elsewhere(self, path, body):
        """Create a row in a second project of the organization and return its id."""
        mine = self.c.project
        self.other = getattr(self, "other", None) or self.c.call(
            "POST", "projects", dict(name="Other", framework="opentelemetry"), scoped=True, status=201)["id"]
        self.c.project = self.other
        try:
            return self.add(path, body)
        finally:
            self.c.project = mine


class Rules(Alerting):
    def setUp(self):
        super().setUp()
        self.channel = self.add("notification-channels", WEBHOOK)
        self.rule = self.add("notification-rules", self.body())

    def body(self, kind="new_error", config=None, **changes):
        return dict(dict(name="Errors", ruleType=kind, config={} if config is None else config, channelId=self.channel), **changes)

    def test_fields(self):
        foreign = self.elsewhere("notification-channels", WEBHOOK)
        for body in (self.body(name=" "), self.body(name=LONG), self.body("nope"), self.body(ruleType=""),
                     self.body(severity="loud"), self.body(channelId=999), self.body(channelId=foreign),
                     dict(name="Errors", ruleType="new_error"), self.body("nope", severity="loud", channelId=999),
                     self.body(severity="loud", channelId=999), self.body("slo_burn_rate", channelId=999)):
            self.refuse("notification-rules", self.rule, body)
        self.refuse("notification-rules", self.rule, BROKEN, 400)
        self.refuse("notification-rules", self.rule, dict(self.body(), channelId="1"), 400)
        self.ask("POST", "notification-rules", self.body(severity="info", name="é" * 100), status=201, scoped=True)
        self.ask("POST", "notification-rules", self.body(name="é" * 101), status=422, scoped=True)
        with self.database() as db, db:
            db.execute("UPDATE notification_channels SET config=CAST('{}' AS BLOB) WHERE id=?", (self.channel,))
        self.ask("POST", "notification-rules", self.body(), status=201, scoped=True)
        self.ask("PUT", f"notification-rules/{self.rule}", self.body(), status=200, scoped=True)

    def test_update(self):
        put = lambda row, body, status: self.ask("PUT", f"notification-rules/{row}", body, status=status, scoped=True)
        put("abc", BROKEN, 400)
        put("abc", self.body(), 400)
        put(999, BROKEN, 400)
        put(999, self.body(name=""), 422)
        put(999, self.body(severity="loud"), 422)
        put(999, self.body(channelId=999), 404)
        put(999, self.body("slo_burn_rate"), 404)
        put(999, self.body(), 404)
        put(self.elsewhere("notification-rules", self.body(channelId=self.elsewhere("notification-channels", WEBHOOK))),
            self.body(), 404)
        changed = put(self.rule, self.body(name=" Renamed ", severity="critical"), 200)
        self.assertEqual((changed["name"], changed["severity"]), ("Renamed", "critical"))

    def test_null_config(self):
        body = self.body(config=None)
        body["config"] = None
        for method, path, status in (("POST", "notification-rules", 201), ("PUT", f"notification-rules/{self.rule}", 200)):
            self.assertIsNone(self.ask(method, path, body, status=status, scoped=True)["config"])
        rules = self.c.call("GET", "notification-rules", scoped=True)["rules"]
        self.assertEqual([rule["config"] for rule in rules], [None, None])

    def test_delete_toggle_snooze(self):
        rules = "notification-rules"
        foreign = self.elsewhere(rules, self.body(channelId=self.elsewhere("notification-channels", WEBHOOK)))
        self.ask("DELETE", f"{rules}/abc", status=400, scoped=True)
        gone = [self.ask("DELETE", f"{rules}/{row}", status=200, scoped=True) for row in (999, foreign, 0, -1)]
        self.assertEqual(len(self.c.call("GET", f"{rules}?projectId={self.other}")), 1)

        toggle = lambda row, body, status: self.ask("POST", f"{rules}/{row}/toggle", body, status=status, scoped=True)
        toggle("abc", None, 400)
        toggle("abc", BROKEN, 400)
        toggle(999, None, 404)
        toggle(999, BROKEN, 400)
        toggle(foreign, None, 404)
        toggle(self.rule, BROKEN, 400)
        toggle(self.rule, dict(enabled="yes"), 400)
        flips = [toggle(self.rule, body, 200) for body in (None, {}, dict(enabled=False), dict(enabled=True))]

        snooze = lambda row, body, status: self.ask("POST", f"{rules}/{row}/snooze", body, status=status, scoped=True)
        snooze("abc", dict(durationMinutes=5), 400)
        snooze("abc", BROKEN, 400)
        snooze(999, BROKEN, 400)
        snooze(999, None, 400)
        snooze(self.rule, None, 400)
        snooze(self.rule, dict(durationMinutes="5"), 400)
        snooze(999, dict(durationMinutes=5), 404)
        snooze(foreign, dict(durationMinutes=5), 404)
        naps = [snooze(self.rule, body, 200) for body in (dict(durationMinutes=5), dict(durationMinutes=0), {})]
        self.assertEqual(gone, [dict(deleted=True)] * 4)
        self.assertEqual([flip["enabled"] for flip in flips], [False, True, False, True])
        self.assertEqual([bool(nap["snoozedUntil"]) for nap in naps], [True, False, False])

    def test_metric_configs(self):
        release = lambda **cfg: self.body("metric_release_regression", dict(dict(metricName="temp"), **cfg))
        metric = lambda **cfg: self.body("metric_threshold", dict(dict(metricName="temp", threshold=1), **cfg))
        many = {f"k{i}": "v" for i in range(21)}
        for body in (
                dict(self.body("metric_release_regression"), config=None), self.body("metric_release_regression", []),
                self.body("metric_release_regression", "text"), release(metricName=5), release(metricName=" "),
                self.body("metric_release_regression"), release(aggregation="max"), release(aggregation="good_ratio"),
                release(thresholdPercent=-1), release(thresholdPercent=1000.5), release(groupBy=["a", "b", "c"]),
                release(groupBy=[" "]), release(groupBy=["a", "service.version"]),
                dict(name="Errors", ruleType="metric_threshold", channelId=self.channel), dict(metric(), config=None),
                self.body("metric_threshold", "text"), metric(groupBy="room"), metric(tags=["room"]),
                metric(aggregation="median"), metric(aggregation="P95"), metric(tags=many), metric(tags={"room": " "}),
                metric(tags={" ": "A"}), metric(groupBy=list("abcdef")), metric(groupBy=["room", " "]),
                metric(groupBy=["room", "room"])):
            self.refuse("notification-rules", self.rule, body)
        for body in (release(aggregation="p95", thresholdPercent=1000, groupBy=["a", "b"]), release(aggregation="avg"),
                     metric(aggregation="good_ratio", tags={"room": "A"}, groupBy=list("abcde")),
                     metric(threshold=0)):
            self.ask("POST", "notification-rules", body, status=201, scoped=True)
            self.ask("PUT", f"notification-rules/{self.rule}", body, status=200, scoped=True)

    def test_slo_configs(self):
        slo = self.add("slos", SLO)
        foreign = self.elsewhere("slos", SLO)
        burn = lambda **cfg: self.body("slo_burn_rate", dict(dict(
            sloId=slo, longWindowMinutes=60, shortWindowMinutes=30, burnRateThreshold=4), **cfg))
        budget = lambda **cfg: self.body("slo_budget_consumed", dict(dict(sloId=slo, consumedPercent=80), **cfg))
        for body in (
                dict(name="Errors", ruleType="slo_burn_rate", channelId=self.channel), self.body("slo_burn_rate", []),
                burn(sloId="1"), burn(longWindowMinutes=1.5), self.body("slo_burn_rate"), burn(longWindowMinutes=4),
                burn(longWindowMinutes=10081), burn(shortWindowMinutes=0), burn(shortWindowMinutes=60),
                burn(burnRateThreshold=0), burn(burnRateThreshold=-1), burn(sloId=0), burn(sloId=999),
                burn(sloId=foreign),
                dict(name="Errors", ruleType="slo_budget_consumed", channelId=self.channel),
                self.body("slo_budget_consumed", "text"), self.body("slo_budget_consumed"),
                budget(consumedPercent=0), budget(consumedPercent=100.5), budget(sloId=0), budget(sloId=-1),
                budget(sloId=999), budget(sloId=foreign)):
            self.refuse("notification-rules", self.rule, body)
        for body in (burn(longWindowMinutes=10080, shortWindowMinutes=1, burnRateThreshold=0.1),
                     budget(consumedPercent=100), budget(consumedPercent=0.5)):
            self.ask("POST", "notification-rules", body, status=201, scoped=True)
            self.ask("PUT", f"notification-rules/{self.rule}", body, status=200, scoped=True)


class Channels(Alerting):
    def setUp(self):
        super().setUp()
        self.channel = self.add("notification-channels", WEBHOOK)

    def body(self, kind, config=None, **changes):
        return dict(dict(name="Sink", channelType=kind, config=config), **changes)

    def refuse(self, body, status=422):
        super().refuse("notification-channels", self.channel, body, status)

    def test_fields(self):
        for body in (dict(WEBHOOK, name=" "), dict(WEBHOOK, name=LONG), dict(WEBHOOK, channelType="sms"),
                     dict(WEBHOOK, channelType=""), dict(name="Sink", config={})):
            self.refuse(body)
        self.refuse(BROKEN, 400)
        self.refuse(dict(WEBHOOK, enabled="yes"), 400)
        self.refuse(dict(WEBHOOK, name=5), 400)

    def test_configs(self):
        pushover = dict(userKey="u", appToken="a", priority=2, retry=30, expire=60)
        for kind, configs in dict(
                email=[dict(recipients=[]), dict(recipients=["a@example.com"] * 11), dict(recipients=["a@example.com", "nope"]),
                       dict(recipients="a@example.com"), dict(recipients=[5])],
                webhook=[dict(url=""), dict(method="POST"), dict(url=5), dict(url="x", headers=[])],
                slack=[dict(webhookUrl=""), dict(channel="#ops"), dict(webhookUrl=["x"])],
                github=[dict(owner="o", repo="r"), dict(token="t", repo="r"), dict(token="t", owner="o"),
                        dict(token="t", owner="o", repo="r", labels="bug")],
                pushover=[dict(appToken="a"), dict(userKey="u"), dict(pushover, retry=29), dict(pushover, expire=0),
                          dict(pushover, expire=10801), dict(pushover, retry=60), dict(pushover, retry=90),
                          dict(pushover, priority="2"), dict(pushover, priority=1.5)],
                telegram=[dict(chatId="1"), dict(botToken=" ", chatId="1"), dict(botToken="secret", chatId="1"),
                          dict(botToken="12:ab cd", chatId="1"), dict(botToken="12:ab"), dict(botToken=12, chatId="1")],
                escalation=[dict(policyId=0), dict(policyId="1"), dict(policyId=999)]).items():
            self.refuse(dict(name="Sink", channelType=kind))
            for config in [None, {}, [], "text", 5, *configs]:
                self.refuse(self.body(kind, config))
        for kind, config in dict(email=dict(recipients=["a@example.com"] * 10), slack=dict(webhookUrl="http://127.0.0.1:1/"),
                                 github=dict(token="t", owner="o", repo="r"), pushover=dict(pushover, retry=59),
                                 telegram=dict(botToken=" 12:ab_-C ", chatId="1")).items():
            self.ask("POST", "notification-channels", self.body(kind, config), status=201, scoped=True)
            self.ask("PUT", f"notification-channels/{self.channel}", self.body(kind, config), status=200, scoped=True)

    def test_escalation_policy_of_another_organization(self):
        there = self.outsider()
        policy = lambda user: dict(name="Night", definition=dict(steps=[dict(delayMinutes=5, targets=[dict(type="user", id=user)])]))
        self.c.call("POST", f"organizations/{there['organizations'][0]['id']}/escalation-policies",
                    policy(there["user"]["id"]), token=there["token"], status=201)
        self.refuse(self.body("escalation", dict(policyId=1)))
        self.c.call("POST", f"{self.root}/escalation-policies", policy(self.owner["user"]["id"]), status=201)
        self.ask("POST", "notification-channels", self.body("escalation", dict(policyId=2)), status=201, scoped=True)

    def test_ids(self):
        channels = "notification-channels"
        foreign = self.elsewhere(channels, WEBHOOK)
        put = lambda row, body, status: self.ask("PUT", f"{channels}/{row}", body, status=status, scoped=True)
        put("abc", BROKEN, 400)
        put("abc", WEBHOOK, 400)
        put(999, BROKEN, 400)
        put(999, dict(WEBHOOK, name=""), 422)
        put(999, dict(WEBHOOK, config={}), 422)
        put(999, WEBHOOK, 404)
        put(foreign, WEBHOOK, 404)
        put(0, WEBHOOK, 404)
        changed = put(self.channel, dict(WEBHOOK, name=" Renamed ", enabled=False), 200)
        self.ask("DELETE", f"{channels}/abc", status=400, scoped=True)
        gone = [self.ask("DELETE", f"{channels}/{row}", status=200, scoped=True) for row in (999, foreign, 0, -1)]
        for row, status in (("abc", 400), (999, 404), (foreign, 404)):
            self.ask("POST", f"{channels}/{row}/test", {}, status=status, scoped=True)
            self.ask("POST", f"{channels}/{row}/test", BROKEN, status=status, scoped=True)
        self.assertEqual(len(self.c.call("GET", f"{channels}?projectId={self.other}")), 1)
        self.assertEqual((changed["name"], gone), ("Renamed", [dict(deleted=True)] * 4))

    def test_history(self):
        for body in (BROKEN, {}, dict(pagination=dict(page=0, pageSize=50)), dict(pagination=dict(page=1, pageSize=101)),
                     dict(PAGE, fromDate="yesterday"), dict(PAGE, toDate="2026-01-01"),
                     dict(PAGE, fromDate="yesterday", toDate="today"), dict(PAGE, fromDate=5)):
            self.ask("POST", "notification-history", body, status=400, scoped=True)
        self.ask("POST", "notification-history", dict(PAGE, fromDate=iso(AT), toDate=iso(AT - 60), search="x"),
                 status=200, scoped=True)


class Objectives(Alerting):
    def setUp(self):
        super().setUp()
        self.slo = self.add("slos", SLO)

    def body(self, kind="endpoint", config=None, **changes):
        return dict(dict(SLO, sliKind=kind, sliConfig={} if config is None else config), **changes)

    def refuse(self, body, status=422, preview=True):
        super().refuse("slos", self.slo, body, status)
        if preview:
            self.ask("POST", "slos/preview", body, status=status, scoped=True)

    def test_ids(self):
        foreign = self.elsewhere("slos", SLO)
        for row in ("abc", "1.5"):
            self.ask("GET", f"slos/{row}", status=400, scoped=True)
            self.ask("PUT", f"slos/{row}", BROKEN, status=400, scoped=True)
            self.ask("PUT", f"slos/{row}", SLO, status=400, scoped=True)
            self.ask("DELETE", f"slos/{row}", status=400, scoped=True)
            self.ask("POST", f"slos/{row}/series", BROKEN, status=400, scoped=True)
            self.ask("POST", f"slos/{row}/series", WINDOW, status=400, scoped=True)
        for row in (999, foreign, 0, -1):
            self.ask("GET", f"slos/{row}", status=404, scoped=True)
            self.ask("PUT", f"slos/{row}", BROKEN, status=400, scoped=True)
            self.ask("PUT", f"slos/{row}", dict(SLO, name=""), status=404, scoped=True)
            self.ask("PUT", f"slos/{row}", SLO, status=404, scoped=True)
            self.ask("DELETE", f"slos/{row}", status=404, scoped=True)
        self.assertEqual(self.c.call("GET", f"slos/{foreign}?projectId={self.other}")["slo"]["name"], "API")

    def test_series(self):
        series = lambda row, body, status: self.ask("POST", f"slos/{row}/series", body, status=status, scoped=True)
        series(self.slo, BROKEN, 400)
        series(self.slo, dict(WINDOW, intervalMinutes="1"), 400)
        series(self.slo, dict(WINDOW, fromDate="yesterday"), 400)
        series(self.slo, dict(WINDOW, toDate="2026-01-01"), 400)
        series(self.slo, dict(fromDate="yesterday", toDate="today"), 400)
        series(self.slo, dict(fromDate=iso(AT), toDate=iso(AT)), 422)
        series(self.slo, dict(fromDate=iso(AT), toDate=iso(AT - 60)), 422)
        series(self.slo, dict(toDate=iso(AT - 2 * 86400)), 422)
        series(999, dict(fromDate=iso(AT), toDate=iso(AT)), 422)
        self.assertEqual(series(999, WINDOW, 200), dict(buckets=[]))
        self.assertEqual(series(self.slo, {}, 200), dict(buckets=[]))

    def test_fields(self):
        for body in (dict(SLO, name=" "), dict(SLO, name=LONG), dict(SLO, description="d" * 2001),
                     dict(SLO, targetPercent=0), dict(SLO, targetPercent=100), dict(SLO, targetPercent=-5),
                     dict(SLO, windowDays=8), dict(name="API", sliKind="endpoint", sliConfig={}),
                     dict(SLO, name="", targetPercent=0, windowDays=8, sliKind="nope")):
            self.refuse(body, preview=False)
        self.refuse(BROKEN, 400)
        self.refuse(dict(SLO, bucketMinutes="5"), 400)
        self.ask("POST", "slos", dict(SLO, windowDays="7"), status=400, scoped=True)
        self.ask("POST", "slos", dict(SLO, name="é" * 100, description="d" * 2000, targetPercent=99.999, windowDays=90,
                                      enabled=False), status=201, scoped=True)
        self.ask("POST", "slos", dict(SLO, name="é" * 101), status=422, scoped=True)

    def test_kinds(self):
        attribute = lambda **a: dict(good="availability", attributes=[dict(dict(key="k", value="v"), **a)])
        for body in (
                self.body("nope"), self.body(""), dict(SLO, sliKind="Endpoint"),
                dict(name="API", windowDays=7, sliKind="endpoint", targetPercent=95), dict(SLO, sliConfig=None),
                self.body("endpoint", []), self.body("endpoint", "text"), self.body("endpoint", dict(good=5)),
                self.body("endpoint"), self.body("endpoint", dict(good="fast")),
                self.body("endpoint", dict(good="latency")),
                self.body("endpoint", dict(good="latency", latencyThresholdMs=-1)),
                self.body("endpoint", dict(good="latency", latencyThresholdMs="5")),
                self.body("span", dict(kind="server")), self.body("span", dict(good="availability", kind=-1)),
                self.body("span", dict(good="availability", kind=6)), self.body("span", dict(kind=6, attributes=[{}])),
                self.body("span", dict(good="availability", attributes=[dict(key=f"k{i}", value="v") for i in range(11)])),
                self.body("span", attribute(key=" ")), self.body("span", attribute(key='a"b')),
                self.body("span", attribute(key="a\\b")), self.body("span", attribute(key="k" * 257)),
                self.body("span", attribute(value="")), self.body("span", dict(attributes=dict(k="v"))),
                self.body("span"), self.body("span", dict(good="latency")), self.body("span", dict(good="apdex")),
                self.body("task", dict(taskName=5)), self.body("task", []),
                self.body("session", dict(includeMessages="yes")), self.body("session", dict(appVersion=2)),
                self.body("monitor"), self.body("monitor", dict(checkIds=[])), self.body("monitor", dict(checkIds=[0, -1])),
                self.body("monitor", dict(checkIds=list(range(1, 52)))), self.body("monitor", dict(checkIds=["1"])),
                self.body("monitor", dict(checkIds=1))):
            self.refuse(body)
        for body in (self.body("endpoint", dict(good="latency", latencyThresholdMs=0.5, endpoint="GET /")),
                     self.body("span", dict(good="latency", latencyThresholdMs=5, kind=5, serviceName="api", name="q",
                                            attributes=[dict(key="k" * 256, value=" ")] * 10)),
                     self.body("task"), self.body("task", dict(taskName="sync")),
                     self.body("session"), self.body("session", dict(appVersion="1.0", includeMessages=True)),
                     dict(self.body("task"), bucketMinutes=7)):
            self.ask("POST", "slos", body, status=201, scoped=True)
            self.ask("PUT", f"slos/{self.slo}", body, status=200, scoped=True)
            self.ask("POST", "slos/preview", body, status=200, scoped=True)

    def test_monitors(self):
        check = dict(name="Up", enabled=False, checkType="http", intervalSeconds=3600, timeoutSeconds=3,
                     failureThreshold=2, config=dict(url="http://127.0.0.1:1/"))
        mine, foreign = self.add("synthetics/checks", check), self.elsewhere("synthetics/checks", check)
        for ids in ([999], [mine, foreign], [mine, 0, 999]):
            self.refuse(self.body("monitor", dict(checkIds=ids)), preview=False)
            self.ask("POST", "slos/preview", self.body("monitor", dict(checkIds=ids)), status=200, scoped=True)
        stored = self.ask("POST", "slos", self.body("monitor", dict(checkIds=[mine, 0, mine, -3])), status=201, scoped=True)
        self.assertEqual(stored["sliConfig"], dict(checkIds=[mine]))

    def test_metrics(self):
        metric = lambda minutes=5, **cfg: self.body("metric", dict(METRIC, **cfg), bucketMinutes=minutes)
        query = lambda text, kind="promql", minutes=5, **cfg: self.body("metric", dict(
            dict(type=kind, query=text, operator="lt", threshold=1), **cfg), bucketMinutes=minutes)
        without = lambda key: self.body("metric", {k: v for k, v in METRIC.items() if k != key}, bucketMinutes=5)
        for body in (
                self.body("metric", bucketMinutes=5), without("metricName"), metric(metricName=5), metric(threshold="42"),
                without("aggregation"), metric(aggregation="count"), metric(aggregation="p95"),
                metric(metricName="browser.web_vital.lcp"), metric(metricName="app.start.duration", aggregation="last"),
                metric(metricName="browser.js_error", aggregation="distribution"),
                metric(metricName="app.crash", aggregation="distribution"),
                metric(aggregation="distribution", missingIsBad=True),
                without("operator"), metric(operator="eq"), metric(operator="GT"), without("threshold"),
                metric(threshold=None), metric(tags={f"k{i}": "v" for i in range(21)}), metric(tags=["room"]),
                metric(7), metric(0), metric(-1), metric(1440), self.body("metric", METRIC),
                query("up", "traceql"), query("up", "sql"), query("up", ""), metric(type="prometheus"),
                metric(query="up"), metric(type="promql"), query("up", metricName="temp"),
                query("up", aggregation="avg"), query("up", tags=dict(room="A")),
                query(""), query("", "logql"), query(" "), query("up", operator="eq"), query("up", threshold=None),
                query("up", minutes=7),
                query("sum(("), query("up[5m]"), query('"text"'), query("up @ start()"), query("up @ end()"),
                query("up offset -5m"), query("max_over_time(up[5m:1m] offset -5m)"), query("rate(up[$nope])"),
                query("x" * 17000),
                query("{", "logql"), query('{service_name="api"}', "logql"),
                query('count_over_time({service_name="api"}[5m] offset -5m)', "logql"),
                query('rate({service_name="api"}[$nope])', "logql"), query("x" * 17000, "logql")):
            self.refuse(body)
        for body in (metric(type="metric"), metric(metricName="browser.web_vital.lcp", aggregation="distribution"),
                     metric(metricName="browser.js_error", aggregation="sum", missingIsBad=True),
                     metric(tags={f"k{i}": "v" for i in range(20)}, operator="gte", threshold=0),
                     metric(60), metric(1), metric(15),
                     query("sum(rate(up[$__rate_interval]))"), query("1", missingIsBad=True), query("up", tags={}),
                     query('sum(count_over_time({service_name="api"}[$__auto]))', "logql")):
            self.ask("POST", "slos", body, status=201, scoped=True)
            self.ask("PUT", f"slos/{self.slo}", body, status=200, scoped=True)
            self.ask("POST", "slos/preview", body, status=200, scoped=True)


class SavedFilters(Alerting):
    def test_requests(self):
        saved = "saved-filters"
        body = lambda **changes: dict(dict(page="logs", name="Errors", query="minSeverity=17"), **changes)
        mine = self.add(saved, body())
        foreign = self.elsewhere(saved, body(name="Theirs"))
        for path in (saved, saved + "?page=", saved + "?page=metrics", saved + "?page=Logs"):
            self.ask("GET", path, status=400, scoped=True)
        for refused in (BROKEN, body(name=5), body(query=["a"])):
            self.ask("POST", saved, refused, status=400, scoped=True)
            self.ask("PUT", f"{saved}/{mine}", refused, status=400, scoped=True)
        for refused in (body(page="metrics"), body(page=""), dict(name="Errors", query="minSeverity=17")):
            self.ask("POST", saved, refused, status=422, scoped=True)
        self.add(saved, body(name="Warnings"))
        for refused in (body(name=" "), body(name="n" * 101), body(name="Other", query="%zz"),
                        body(name="Other", query="a=1;b=2"), body(name="Other", query=""),
                        body(name="Other", query="page=2&status=error&search="),
                        body(name="Other", query="search=" + "s" * 8200), body(name=" warnings ")):
            self.ask("POST", saved, refused, status=422, scoped=True)
            self.ask("PUT", f"{saved}/{mine}", refused, status=422, scoped=True)
        self.ask("POST", saved, body(page="spans", name="errors", query="status=error&minSeverity=17"), status=201, scoped=True)
        self.ask("POST", saved, body(name="é" * 100, query="?search=a&search=b&x=1"), status=201, scoped=True)

        put = lambda row, changes, status: self.ask("PUT", f"{saved}/{row}", changes, status=status, scoped=True)
        put("abc", BROKEN, 400)
        put("abc", {}, 400)
        put(999, BROKEN, 400)
        put(999, dict(name=""), 404)
        put(999, {}, 404)
        put(foreign, dict(name="Mine"), 404)
        put(mine, dict(name="WARNINGS"), 422)
        put(mine, dict(name="Fine", query="%zz"), 422)
        self.assertEqual(put(mine, dict(name=" ERRORS "), 200)["name"], "ERRORS")
        self.assertEqual(put(mine, {}, 200)["query"], "minSeverity=17")
        self.assertEqual(put(mine, dict(query="traceId=abc&kind=2"), 200)["query"], "traceId=abc")
        self.ask("DELETE", f"{saved}/abc", status=400, scoped=True)
        self.ask("DELETE", f"{saved}/999", status=404, scoped=True)
        self.ask("DELETE", f"{saved}/{foreign}", status=404, scoped=True)
        self.assertEqual(self.ask("DELETE", f"{saved}/{mine}", status=200, scoped=True), {})
        self.ask("DELETE", f"{saved}/{mine}", status=404, scoped=True)

    def test_limit(self):
        first = self.add("saved-filters", dict(page="logs", name="f0", query="search=a"))
        for i in range(1, 100):
            self.add("saved-filters", dict(page="logs", name=f"f{i}", query="search=a"))
        self.ask("POST", "saved-filters", dict(page="logs", name="f100", query="search=a"), status=422, scoped=True)
        self.ask("POST", "saved-filters", dict(page="logs", name="f1", query="search=a"), status=422, scoped=True)
        self.ask("POST", "saved-filters", dict(page="spans", name="f1", query="status=error"), status=201, scoped=True)
        self.ask("PUT", f"saved-filters/{first}", dict(name="renamed", query="search=b"), status=200, scoped=True)


if __name__ == "__main__":
    unittest.main()
