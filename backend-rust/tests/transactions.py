"""A deferred foreign key fails only after a successful INSERT and response construction."""
from contextlib import closing
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import tempfile
import time
import unittest

from cancellation import DatabaseCase
from server import fresh, serve


class Transactions(DatabaseCase):
    def test_commit_failure(self):
        self.c=self.enterContext(fresh())
        self.c.register()
        postgres="POSTGRES_HOST" in os.getenv("TEST_DATABASES","")
        self.sql("""
        CREATE TABLE commit_test_parent(id INTEGER PRIMARY KEY);
        CREATE TABLE commit_test_child(id INTEGER REFERENCES commit_test_parent(id)
            DEFERRABLE INITIALLY DEFERRED);
        """)
        if postgres:
            self.sql("""
            CREATE FUNCTION commit_test() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO commit_test_child VALUES(1); RETURN NEW; END $$;
            CREATE TRIGGER commit_test AFTER INSERT ON saved_filters
                FOR EACH ROW EXECUTE FUNCTION commit_test();
            """)
        else:
            self.sql("""
            CREATE TRIGGER commit_test AFTER INSERT ON saved_filters
                BEGIN INSERT INTO commit_test_child VALUES(1); END;
            """)
        data=dict(name="Errors",query="search=x",page="logs")
        result=self.c.call("POST","saved-filters",data,scoped=True,status=500)
        self.assertEqual(result,b"")
        self.assertEqual(self.sql("SELECT name FROM saved_filters"),[])
        self.assertEqual(self.sql("SELECT id FROM commit_test_child"),[])
        # Go SQLite leaves its writer locked after this injected commit failure.
        # PostgreSQL and the Rust SQLite builds must immediately accept a retry.
        if not (postgres or os.getenv("TEST_COMMIT_RECOVERY")):
            return
        self.sql("INSERT INTO commit_test_parent VALUES(1);")
        self.assertEqual(self.c.call("POST","saved-filters",data,scoped=True,status=201)["name"],"Errors")
        self.assertEqual(self.sql("SELECT id FROM commit_test_child"),["1"])


def stored(directory,sql):
    """Runs SQL on the telemetry file of a stopped server and returns the first column."""
    if os.getenv("TEST_TELEMETRY")=="duckdb":
        command=["duckdb","-noheader","-csv",str(directory/"traceway_telemetry.duckdb"),sql]
        return subprocess.run(command,check=True,capture_output=True,text=True).stdout.split()
    with closing(sqlite3.connect(directory/"traceway_telemetry.db")) as db:
        rows=[str(row[0]) for row in db.execute(sql)]
        db.commit()
        return rows


@unittest.skipUnless(os.getenv("TEST_COMMIT_RECOVERY"),"Go stores each table on its own")
class Uploads(unittest.TestCase):
    """An upload whose last table cannot be written leaves no row in the others, and the next one is stored."""
    def upload(self,c,name,*,fail,status=200):
        now=time.time_ns()
        text=lambda k,v:dict(key=k,value=dict(stringValue=v))
        event=dict(timeUnixNano=str(now),name="exception",attributes=[text("exception.type","Broken"),text("exception.stacktrace","Broken: x")])
        spans=[dict(traceId=secrets.token_hex(16),spanId=secrets.token_hex(8),name=name,kind=2,
                    startTimeUnixNano=str(now),endTimeUnixNano=str(now+1000),events=[event]*fail,
                    attributes=[text("http.request.method","GET"),text("http.route",name)]) for _ in range(50)]
        c.call("POST","otel/v1/traces",dict(resourceSpans=[dict(scopeSpans=[dict(spans=spans)])]),token=c.ingest,status=status)

    def test_failed_upload(self):
        directory=Path(self.enterContext(tempfile.TemporaryDirectory()))
        secret=secrets.token_hex(32)
        with serve(os.environ["SERVER"],directory,secret) as c:
            c.register()
            ingest=c.ingest
        stored(directory,"ALTER TABLE exceptions_v2 RENAME TO gone")
        with serve(os.environ["SERVER"],directory,secret) as c:
            c.ingest=ingest
            for _ in range(3):
                self.upload(c,"/refused",fail=True,status=500)
            self.upload(c,"/kept",fail=False)
        for table in ("spans_v2","endpoints_v2"):
            self.assertEqual(stored(directory,f"SELECT count(*) FROM {table}"),["50"],table)
            self.assertEqual(stored(directory,f"SELECT count(*) FROM {table} WHERE {'name' if table=='spans_v2' else 'endpoint'} LIKE '%/kept'"),["50"],table)


if __name__=="__main__":
    unittest.main()
