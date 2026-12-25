"""Requests that arrive at the same moment and can't all have what they ask for."""
from collections import Counter
from http.client import HTTPConnection
import json
import os
import threading
import time
import unittest

from server import CLICKHOUSE, REGISTRATION, fresh

N = 8


class Races(unittest.TestCase):
    def together(self, c, method, path, bodies, token=True):
        """Sends the requests over connections that are open already, and returns their statuses."""
        barrier, statuses = threading.Barrier(len(bodies)), []
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + c.token

        def send(body):
            conn = HTTPConnection("127.0.0.1", c.conn.port, timeout=30)
            conn.connect()
            barrier.wait()
            conn.request(method, f"/api/{path}?projectId={c.project}", json.dumps(body), headers)
            statuses.append(conn.getresponse().status)
            conn.close()
        threads = [threading.Thread(target=send, args=(body,)) for body in bodies]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        return Counter(statuses)

    def test_one_of_a_name(self):
        """The first takes a name, an address or a place, and the others are told that it is taken."""
        with fresh() as c:
            org = c.register()["organizations"][0]["id"]
            c.call("POST", f"organizations/{org}/teams", dict(name="Shift", memberUserIds=[1]), status=201)
            at = f"organizations/{org}/"
            layer = dict(name="All", rotationType="daily", rotationStart="2026-01-01", handoffTime="09:00", userIds=[1])
            steps = [dict(delayMinutes=2, targets=[dict(type="user", id=1)])]
            for n in range(2):
                for path, body, refused in (
                        ("saved-filters", dict(page="logs", name=f"F{n}", query="search=a"), 422),
                        (at + "teams", dict(name=f"T{n}"), 422),
                        (at + "schedules", dict(name=f"S{n}", teamId=1, timezone="UTC", definition=dict(layers=[layer])), 422),
                        (at + "escalation-policies", dict(name=f"P{n}", definition=dict(steps=steps)), 422),
                        (at + "invitations", dict(email=f"guest{n}@example.com", role="user"), 409),
                        ("contact-methods", dict(methodType="email", config=dict(email=f"me{n}@example.com")), 422)):
                    with self.subTest(path=path):
                        self.assertEqual(self.together(c, "POST", path, [body] * N), {201: 1, refused: N - 1})

    def test_every_edit_counts(self):
        """The widgets of a dashboard are stored as one document."""
        with fresh() as c:
            org = c.register()["organizations"][0]["id"]
            board = c.call("POST", "dashboards", dict(name="Board", organizationId=org), scoped=True, status=201)["id"]
            source = dict(name="time")
            titles = {f"W{n}" for n in range(4 * N)}
            for n in range(4):
                widgets = [dict(title=f"W{n * N + i}", widgetType="line_chart", config=dict(sources=[source])) for i in range(N)]
                self.assertEqual(self.together(c, "POST", f"dashboards/{board}/widgets", widgets), {201: N})
            stored = c.call("GET", f"dashboards/{board}", scoped=True)["widgets"]
            self.assertEqual({w["title"] for w in stored}, titles)

    def test_one_organization(self):
        """A self-hosted instance has one, whoever registers first."""
        with fresh() as c:
            bodies = [{**REGISTRATION, "email": f"user{n}@example.com"} for n in range(N)]
            self.assertEqual(self.together(c, "POST", "register", bodies, token=False), {201: 1, 409: N - 1})

    @unittest.skipUnless(CLICKHOUSE, "SQLite has a single writer")
    def test_a_locked_row_delays_only_who_needs_it(self):
        from replicas import session
        with fresh() as c:
            c.register()
            filters = [c.call("POST", "saved-filters", dict(page="logs", name=name, query="search=a"),
                              scoped=True, status=201)["id"] for name in ("One", "Two")]
            other = session()
            self.addCleanup(other.communicate)
            other.stdin.write(f"BEGIN; SELECT 'locked' FROM notification_channels FOR UPDATE; "
                              f"SELECT 'locked' FROM saved_filters WHERE id={filters[0]} FOR UPDATE;\n")
            other.stdin.flush()
            self.assertEqual(other.stdout.readline().strip(), "locked")
            waiting = threading.Thread(target=self.together,
                                       args=(c, "DELETE", f"saved-filters/{filters[0]}", [{}] * 3))
            waiting.start()
            time.sleep(.3)
            started = time.monotonic()
            for n in range(20):
                c.call("PUT", "me/preferences/language", dict(locale="en"))
                c.call("POST", "contact-methods", dict(methodType="email", config=dict(email=f"me{n}@example.com")), status=201)
            self.assertLess(time.monotonic() - started, 2)
            self.assertTrue(waiting.is_alive())
            other.communicate("ROLLBACK;\n", timeout=20)
            waiting.join(20)
            self.assertFalse(waiting.is_alive())


if __name__ == "__main__":
    unittest.main()
