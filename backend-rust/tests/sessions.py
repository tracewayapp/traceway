"""Sessions: a recorded end stays, lists sort by the duration shown, and a refused report leaves nothing behind."""
import time
import unittest
from uuid import UUID

from server import AT, CLICKHOUSE, EMPTY, PAGE, WINDOW, clickhouse, fresh, iso


def session(n):
    return str(UUID(int=0xabc000 + n))


def event(name, sid, at, start=None, **extra):
    fields = {"session.id": sid, **extra}
    if start is not None:
        fields["traceway.session.started_at"] = str(int(start * 1000))
    return dict(eventName=name, timeUnixNano=str(int(at * 1000) * 10**6), severityNumber=9,
                attributes=[dict(key=k, value=dict(stringValue=v)) for k, v in fields.items()])


class Sessions(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register(framework="react")

    def send(self, *events, status=200):
        self.c.call("POST", "otel/v1/logs", dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=list(events))])]),
                    token=self.c.ingest, status=status)

    def report(self, status=200, **frame):
        self.c.call("POST", "report", dict(collectionFrames=[frame]), token=self.c.ingest, status=status)

    def list(self, **options):
        return self.c.call("POST", "sessions", {**WINDOW, **PAGE, **options}, scoped=True)

    def test_end_stays(self):
        one, two, three = map(session, range(3))
        self.send(event("session.start", one, AT), event("session.start", two, AT + 1))
        self.send(event("session.end", one, AT + 40, AT), event("session.end", two, AT + 31, AT + 1))
        # What an SDK sends after the end: an attribute update, over either protocol.
        self.send(event("traceway.session.update", one, AT + 50, AT, customer="West"))
        self.report(sessions=[dict(id=two, startedAt=iso(AT + 1), attributes=dict(customer="East")),
                              dict(id=three, startedAt=iso(AT + 2), attributes={})])
        rows = {r["id"]: r for r in self.list()["data"]}
        self.assertEqual((rows[one]["endedAt"], rows[one]["duration"]), (iso(AT + 40), 40 * 10**9))
        self.assertEqual((rows[two]["endedAt"], rows[two]["duration"]), (iso(AT + 31), 30 * 10**9))
        self.assertEqual([rows[k]["attributes"]["customer"] for k in (one, two)], ["West", "East"])
        self.assertNotIn("endedAt", rows[three])
        # A later end wins, and one without a length does not shorten the session where rows are updated.
        self.send(event("session.end", one, AT + 60, AT))
        self.assertEqual(self.list(search=one)["data"][0]["duration"], 60 * 10**9)
        self.report(sessions=[dict(id=two, startedAt=iso(AT + 1), endedAt=iso(AT + 1))])
        self.send(event("session.end", one, AT, AT))
        lengths = [self.list(search=k)["data"][0]["duration"] for k in (one, two)]
        self.assertEqual(lengths, [0, 0] if CLICKHOUSE else [60 * 10**9, 30 * 10**9])

    def test_duration_order(self):
        starts = [event("session.start", session(n), AT + n) for n in range(6)]
        # Without a recording a session is as long as its end says, capped at 65 minutes.
        self.send(*starts, event("session.end", session(0), AT + 10, AT), event("session.end", session(1), AT + 21, AT + 1),
                  event("session.end", session(2), AT + 2 + 7200, AT + 2))
        def segment(n, i, at):
            return dict(sessionId=session(n), segmentIndex=i, endedAt=iso(at), events=[dict(type=3, timestamp=at * 1000)])
        # With one it lasts until its last activity (15 s), its end when that follows (30 s) or the last
        # activity inside the cap (5 s).
        self.send(event("session.end", session(4), AT + 34, AT + 4))
        self.c.call("POST", "recordings", dict(segments=[segment(3, 0, AT + 8), segment(3, 1, AT + 18), segment(4, 0, AT + 14),
            segment(5, 0, AT + 10), segment(5, 1, AT + 5 + 4000)]), token=self.c.ingest)
        for _ in range(80):
            if sum(r["hasRecording"] for r in self.list()["data"]) == 3:
                break
            time.sleep(.1)
        time.sleep(1.5)
        order, lengths = [2, 4, 1, 3, 0, 5], [3900, 30, 20, 15, 10, 5]
        def durations(**options):
            answer = self.list(orderBy="duration", **options)
            self.assertEqual(answer["pagination"]["total"], 6)
            return [(r["id"], r["duration"] // 10**9) for r in answer["data"]]
        want = [(session(n), length) for n, length in zip(order, lengths)]
        self.assertEqual(durations(), want)
        self.assertEqual(durations(sortDirection="asc"), want[::-1])
        self.assertEqual(durations(pagination=dict(page=2, pageSize=4)), want[4:])
        self.assertEqual(self.list(orderBy="duration", search="nobody")["data"], EMPTY)

    def test_reads_stay_within_a_day(self):
        """What arrived more than a day from the session's start belongs to no read of it, whatever the page asks for."""
        old, near = session(1), session(2)
        self.send(event("session.start", old, AT - 3 * 86400), event("session.start", near, AT))
        self.c.call("POST", "recordings", dict(segments=[dict(sessionId=sid, segmentIndex=0, endedAt=iso(AT + 5),
            events=[dict(type=3, timestamp=AT * 1000)]) for sid in (old, near)]), token=self.c.ingest)
        def detail(sid, body):
            return self.c.call("POST", "sessions/" + sid, body, scoped=True)["session"]
        for _ in range(80):
            if detail(near, {})["hasRecording"]:
                break
            time.sleep(.1)
        for start, sid, shown in [(AT - 3 * 86400, old, False), (AT, near, True)]:
            for body in ({}, dict(startedAt=iso(start)), dict(startedAt=iso(start - 40 * 86400)), dict(startedAt="soon")):
                self.assertEqual(detail(sid, body)["hasRecording"], shown, (sid, body))
            for query in ("", "?startedAt=" + iso(start), "?startedAt=" + iso(start + 40 * 86400), "?startedAt=soon"):
                events = self.c.call("GET", f"sessions/{sid}/recording{query}", scoped=True)["events"]
                self.assertEqual(len(events), int(shown), (sid, query))

    @unittest.skipUnless(CLICKHOUSE, "writes each table on its own")
    def test_refused_report(self):
        """When the spans cannot be written nothing else is, so the SDK's retry stores every row once."""
        sid = session(1)
        run = dict(id=str(UUID(int=77)), endpoint="GET /orders", recordedAt=iso(AT), duration=10**6, statusCode=200)
        replay = dict(sessionId=sid, segmentIndex=0, events=[dict(type=3, timestamp=AT * 1000)])
        frame = dict(traces=[run], sessions=[dict(id=sid, startedAt=iso(AT))], sessionRecordings=[replay])
        clickhouse("ALTER TABLE spans_v2 ADD CONSTRAINT refuse CHECK name != 'GET /orders'")
        self.report(500, **frame)
        clickhouse("ALTER TABLE spans_v2 DROP CONSTRAINT refuse")
        time.sleep(3)
        counts = "SELECT (SELECT count() FROM endpoints_v2), (SELECT count() FROM sessions), (SELECT count() FROM session_recordings)"
        self.assertEqual(clickhouse(counts).split(), ["0", "0", "0"])
        self.report(**frame)
        self.assertEqual(clickhouse(counts).split()[:2], ["1", "1"])

    @unittest.skipUnless(CLICKHOUSE, "the embedded stores write a request in one transaction")
    def test_a_retried_request_stores_its_errors_once(self):
        """The tables of a request are written in an order: what a retry must not find stored goes last."""
        lost = {"exception.type": "E", "exception.message": "lost"}
        batch = [event("traceway.session.update", session(2), AT, AT), event("exception", session(2), AT, AT, **lost)]
        frame = dict(metrics=[dict(name="load", value=1, recordedAt=iso(AT))], sessions=[dict(id=session(3), startedAt=iso(AT))],
                     stackTraces=[dict(stackTrace="E: lost", recordedAt=iso(AT))],
                     traces=[dict(id=str(UUID(int=78)), endpoint="GET /x", recordedAt=iso(AT), statusCode=200)])
        for table, later, send in (
                ("log_records", ("sessions", "exceptions_v2"),
                 lambda status: self.send(*batch, status=status)),
                ("endpoints_v2", ("sessions", "exceptions_v2", "metric_points"), lambda status: self.report(status, **frame))):
            def counts():
                return [clickhouse(f"SELECT count() FROM {name}").strip() for name in later]
            for name in later:
                clickhouse(f"TRUNCATE TABLE {name}")
            clickhouse(f"ALTER TABLE {table} ADD CONSTRAINT refuse CHECK 0")
            send(500)
            time.sleep(1)
            self.assertEqual(counts(), ["0"] * len(later), table)
            clickhouse(f"ALTER TABLE {table} DROP CONSTRAINT refuse")
            send(200)
            self.assertEqual(counts(), ["1"] * len(later), table)


if __name__ == "__main__":
    unittest.main()
