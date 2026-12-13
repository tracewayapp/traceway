from contextlib import closing
import sqlite3
import statistics
import sys
import time
import unittest

from server import fresh, PAGE, WINDOW, AT, iso
from issues import batch, HASH, PATH


class Archive(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.org = self.c.register()["organizations"][0]["id"]
        self.c.call("POST", "otel/v1/logs", batch(), token=self.c.ingest)

    def change(self, action="archive", hashes=(HASH,), status=200, resolve=False):
        return self.c.call("POST", PATH + "/" + action, dict(hashes=hashes, resolvePages=resolve),
                           scoped=True, status=status)

    def test_limit(self):
        self.change(hashes=[], status=400)
        self.change(hashes=[HASH]*101, status=422)
        self.assertEqual(self.change(hashes=[HASH]*100), {"archived":100,"resolvedPages":0})
        def count(include=False):
            query = {**PAGE, **WINDOW, "includeArchived":include}
            return self.c.call("POST", PATH, query, scoped=True)["pagination"]["total"]
        self.assertEqual(count(), 2)
        self.assertEqual(count(True), 3)
        self.assertEqual(self.change("unarchive"), {"unarchived":1})
        self.assertEqual(count(), 3)

    def test_cancel_pending(self):
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db:
            with db:
                for kind in ("new_error", "error_regression", "check_down"):
                    page = db.execute("""INSERT INTO pages(organization_id,project_id,rule_type,
                        dedup_key,last_event_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?)""",
                        (self.org,self.c.project,kind,kind+"|"+HASH,*[iso(AT)]*3)).lastrowid
                    notice = db.execute("INSERT INTO page_notifications(page_id,created_at) VALUES(?,?)",
                                        (page,iso(AT))).lastrowid
                    db.execute("""INSERT INTO notification_outbox(kind,adapter_type,next_attempt_at,
                        cancel_key,page_notification_id,created_at) VALUES('page','email',?,?,?,?)""",
                        (iso(AT+86400),f"page:{page}",notice,iso(AT)))
            self.assertEqual(self.change()["resolvedPages"], 0)
            self.assertEqual(self.change(resolve=True)["resolvedPages"], 2)
            self.assertEqual(self.change(resolve=True)["resolvedPages"], 0)
            for table, expected in [("pages","resolved"),("page_notifications","cancelled"),
                                    ("notification_outbox","cancelled")]:
                self.assertEqual(db.execute(f"SELECT count(*) FROM {table} WHERE status=?",
                                            (expected,)).fetchone()[0], 2)

    def bench(self):
        samples = []
        for _ in range(55):
            start = time.perf_counter_ns()
            self.change()
            self.change("unarchive")
            samples.append((time.perf_counter_ns()-start)/1000)
        print(statistics.median(samples[5:]), sorted(samples[5:])[47])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Archive("bench").debug()
    else:
        unittest.main()
