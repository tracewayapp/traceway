"""V2_MOVE_OVER: legacy trace tables copied into the V2 tables at startup, resumable.

SERVER runs the assertions. With GO_SERVER set too, both binaries move the same history and must
write the same V2 rows."""

import json
import os
import secrets
import shutil
import sqlite3
import subprocess
import tempfile
import time
import unittest
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path

from server import SQLITE_TELEMETRY, serve

PROJECT = "11111111-2222-3333-4444-555555555555"
NIL = "00000000-0000-0000-0000-000000000000"
OTEL_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
ENDPOINT = "aaaaaaaa-0000-4000-8000-000000000001"
TASK = "aaaaaaaa-0000-4000-8000-000000000002"
NATIVE_TASK = "aaaaaaaa-0000-4000-8000-000000000003"
AI = "aaaaaaaa-0000-4000-8000-000000000004"
DAY = datetime.now(timezone.utc).replace(hour=10, minute=0, second=0, microsecond=0) - timedelta(days=2)
TABLES = ("endpoints_v2", "tasks_v2", "ai_traces_v2", "exceptions_v2", "spans_v2")
LEGACY = ("endpoints", "tasks", "ai_traces", "exception_stack_traces", "spans")
# Every legacy table holds the day; endpoints also reaches back past V2_MOVE_OVER_OLDEST (three days earlier).
DONE = sorted([(t, DAY.strftime("%Y-%m-%d"), "done") for t in LEGACY]
              + [("endpoints", (DAY - timedelta(days=n)).strftime("%Y-%m-%d"), "done") for n in (1, 2, 3)])


def at(base, seconds=0):
    return (base + timedelta(seconds=seconds)).strftime("%Y-%m-%dT%H:%M:%S.%f000Z")


def legacy(db):
    t = DAY
    db.executemany("""INSERT INTO endpoints(id,project_id,endpoint,duration,recorded_at,status_code,body_size,client_ip,
        attributes,app_version,server_name,distributed_trace_id,span_id,is_stream,is_root) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", [
        (ENDPOINT, PROJECT, "GET /orders", 5_000_000, at(t), 503, 12, "10.0.0.1",
         json.dumps({"traceway.otel.trace_id": OTEL_TRACE.upper(), "traceway.otel.kind": "2", "user": "u1"}),
         "1.0", "api", None, "00000000-0000-0000-00f0-67aa0ba902b7", 0, 1),
        (NIL, PROJECT, "GET /health", 1_000, at(t, 1), 200, 0, "", "{}", "1.0", "api",
         "b3a1c2d4-e5f6-4789-8abc-def012345678", None, 0, 1),
        (ENDPOINT, PROJECT, "GET /old", 1_000, at(t - timedelta(days=10)), 200, 0, "", "{}", "", "api", None, None, 0, 1),
    ])
    db.executemany("""INSERT INTO tasks(id,project_id,task_name,duration,recorded_at,client_ip,attributes,app_version,
        server_name,distributed_trace_id,span_id,is_root) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""", [
        (TASK, PROJECT, "email", 2_000_000_000, at(t, 30), "", "{}", "", "worker", OTEL_TRACE,
         "00000000-0000-0000-1111-222233334444", 1),
        (NATIVE_TASK, PROJECT, "cleanup", 7_000, at(t, 40), "", '{"job":"1"}', "", "worker", None, None, 1),
    ])
    db.execute("""INSERT INTO ai_traces(id,project_id,recorded_at,duration,status_code,model,response_model,provider,operation,
        input_tokens,output_tokens,total_tokens,cached_tokens,reasoning_tokens,input_cost,output_cost,total_cost,trace_name,
        user_id,finish_reason,server_name,app_version,storage_key,attributes,distributed_trace_id,is_root,conversation_id,
        tool_call_count,tool_names,flagged,flagged_terms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        (AI, PROJECT, at(t, 50), 900, 0, "gpt", "gpt-1", "openai", "chat", 10, 20, 30, 1, 2, 0.5, 0.25, 0.75, "answer",
         "u1", "stop", "api", "1.0", "", '{"a":"b"}', None, 1, "c1", 1, "search", 0, ""))
    db.executemany("""INSERT INTO exception_stack_traces(id,project_id,trace_id,trace_type,exception_hash,stack_trace,recorded_at,
        attributes,app_version,server_name,is_message,distributed_trace_id,session_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""", [
        ("bbbbbbbb-0000-4000-8000-000000000001", PROJECT, ENDPOINT, "endpoint", "h1", "boom", at(t, 2), "{}", "1.0",
         "api", 0, None, None),
        ("bbbbbbbb-0000-4000-8000-000000000002", PROJECT, NIL, "endpoint", "h2", "lost", at(t, 3), "{}", "", "api", 0,
         "C0FFEE00-1111-2222-3333-444455556666", "dddddddd-0000-4000-8000-000000000001"),
        ("bbbbbbbb-0000-4000-8000-000000000003", PROJECT, "cccccccc-0000-4000-8000-000000000009", "task", "h3", "gone",
         at(t, 4), "{}", "", "api", 1, None, None),
    ])
    db.executemany("""INSERT INTO spans(id,trace_id,project_id,name,start_time,duration,recorded_at,parent_span_id,attributes)
        VALUES(?,?,?,?,?,?,?,?,?)""", [
        ("00000000-0000-0000-0011-223344556677", ENDPOINT, PROJECT, "SELECT", at(t, 0.5), 1_000_000, at(t, 0.5),
         "00000000-0000-0000-00f0-67aa0ba902b7", '{"db.statement":"select 1","traceway.otel.span_id":"x"}'),
        ("eeeeeeee-0000-4000-8000-000000000001", NATIVE_TASK, PROJECT, "step", at(t, 40), 3_000, at(t, 40), None, "{}"),
    ])


def dump(db):
    rows = {}
    for table in TABLES:
        cursor = db.execute(f"SELECT * FROM {table}")
        names = [c[0] for c in cursor.description]
        rows[table] = sorted(json.dumps({n: (v.hex() if isinstance(v, bytes) else v) for n, v in zip(names, r)},
                                        sort_keys=True) for r in cursor)
    return rows


def move(binary, settings=None, prepare=None):
    with tempfile.TemporaryDirectory() as d:
        directory, key = Path(d), secrets.token_hex(32)
        with serve(binary, directory, key):
            pass
        telemetry = directory / "traceway_telemetry.db"
        with closing(sqlite3.connect(telemetry)) as db, db:
            legacy(db)
        env = dict(V2_MOVE_OVER="true", V2_MOVE_OVER_OLDEST=(DAY - timedelta(days=3)).strftime("%Y-%m-%d"),
                   V2_MOVE_OVER_WORKERS="2", **(settings or {}))
        if prepare:
            prepare(directory, binary, key, env)
        with serve(binary, directory, key, settings=env):
            for _ in range(400):
                with closing(sqlite3.connect(directory / "traceway.db")) as main:
                    states = main.execute("SELECT source_table, day, state FROM v2_move_over_days").fetchall()
                if sorted(states) == DONE:
                    break
                time.sleep(.05)
            else:
                raise AssertionError(f"move-over did not finish: {states}")
        with closing(sqlite3.connect(telemetry)) as db:
            return dump(db), sorted(states)


@unittest.skipUnless(SQLITE_TELEMETRY, "reads the SQLite telemetry database")
class MoveOver(unittest.TestCase):
    def test_move(self):
        rows, states = move(os.environ["SERVER"])
        self.assertEqual(states, DONE)
        endpoints = [json.loads(r) for r in rows["endpoints_v2"]]
        self.assertEqual(len(endpoints), 2, "a day before V2_MOVE_OVER_OLDEST stays behind")
        orders = next(e for e in endpoints if e["endpoint"] == "GET /orders")
        self.assertEqual((orders["trace_id"], orders["span_id"]), (OTEL_TRACE, "00f067aa0ba902b7"))
        self.assertEqual(json.loads(orders["attributes"]), {"user": "u1"})
        health = next(e for e in endpoints if e["endpoint"] == "GET /health")
        self.assertNotEqual(health["id"], NIL)
        self.assertEqual(health["trace_id"], "b3a1c2d4e5f647898abcdef012345678")
        tasks = {t["task_name"]: t for t in map(json.loads, rows["tasks_v2"])}
        self.assertTrue(tasks["email"]["recorded_at"].startswith(at(DAY, 28)[:19]), "an OTel task moves to its start")
        self.assertEqual(tasks["cleanup"]["span_id"], NATIVE_TASK.replace("-", ""))
        exceptions = {e["exception_hash"]: e for e in map(json.loads, rows["exceptions_v2"])}
        self.assertEqual((exceptions["h1"]["trace_id"], exceptions["h1"]["span_id"]), (OTEL_TRACE, "00f067aa0ba902b7"))
        # The nil owner id matches the endpoint stored with the nil id, nearest in time.
        self.assertEqual((exceptions["h2"]["trace_id"], exceptions["h2"]["trace_type"]),
                         ("b3a1c2d4e5f647898abcdef012345678", "endpoint"))
        self.assertEqual(exceptions["h3"]["trace_id"], "cccccccc000040008000000000000009")
        spans = {s["name"]: s for s in map(json.loads, rows["spans_v2"])}
        self.assertEqual((spans["SELECT"]["trace_id"], spans["SELECT"]["parent_span_id"], spans["SELECT"]["service_name"]),
                         (OTEL_TRACE, "00f067aa0ba902b7", "api"))
        self.assertEqual(spans["step"]["parent_span_id"], NATIVE_TASK.replace("-", ""))
        self.assertEqual(spans["GET /orders"]["status_code"], 2)
        self.assertEqual(len(rows["spans_v2"]), 7)
        if go := os.getenv("GO_SERVER"):
            self.assertEqual(move(go), (rows, states))

    def test_resume(self):
        label = DAY.strftime("%Y-%m-%d")

        def interrupted(directory, binary, key, env):
            # A pass stopped after writing part of the day: the progress says started and half the rows are in.
            with serve(binary, directory, key, settings=env):
                for _ in range(400):
                    with closing(sqlite3.connect(directory / "traceway.db")) as main:
                        if sorted(main.execute("SELECT source_table, day, state FROM v2_move_over_days")) == DONE:
                            break
                    time.sleep(.05)
            with closing(sqlite3.connect(directory / "traceway.db")) as main, main:
                main.execute("UPDATE v2_move_over_days SET state='started' WHERE day=?", (label,))
            with closing(sqlite3.connect(directory / "traceway_telemetry.db")) as db, db:
                db.execute("DELETE FROM endpoints_v2 WHERE endpoint='GET /health'")
                db.execute("DELETE FROM spans_v2 WHERE name='step'")

        rows, _ = move(os.environ["SERVER"], prepare=interrupted)
        fresh, _ = move(os.environ["SERVER"])
        self.assertEqual(rows, fresh, "a resumed day writes each row once")


DATABASES = json.loads(os.getenv("TEST_DATABASES", "{}"))


def clickhouse(sql, data=None, database=None):
    from urllib.request import Request, urlopen
    from urllib.parse import urlencode
    query = dict(database=database or DATABASES["CLICKHOUSE_DATABASE"], query=sql, date_time_input_format="best_effort")
    request = Request(DATABASES["CLICKHOUSE_HTTP_URL"] + "/?" + urlencode(query), data=data or b"",
                      headers={"X-ClickHouse-User": DATABASES["CLICKHOUSE_USERNAME"],
                               "X-ClickHouse-Key": DATABASES["CLICKHOUSE_PASSWORD"]})
    with urlopen(request) as response:
        return response.read().decode("utf-8", "surrogateescape")


def postgres(sql):
    return subprocess.run(["psql", "-At", "-h", DATABASES["POSTGRES_HOST"], "-p", DATABASES["POSTGRES_PORT"],
                           "-U", DATABASES["POSTGRES_USERNAME"], "-d", DATABASES["POSTGRES_DATABASE"], "-c", sql],
                          env=dict(os.environ, PGPASSWORD=DATABASES["POSTGRES_PASSWORD"]),
                          check=True, capture_output=True, text=True).stdout


class Rows:
    """Collects the legacy inserts of legacy() and replays them into ClickHouse."""

    def __init__(self):
        self.rows = []

    def executemany(self, sql, rows):
        table = sql.split("INSERT INTO ")[1].split("(")[0].strip()
        columns = [c.strip() for c in sql.split("(")[1].split(")")[0].split(",")]
        self.rows += [(table, dict(zip(columns, r))) for r in rows]

    def execute(self, sql, row):
        self.executemany(sql, [row])


@unittest.skipUnless(DATABASES.get("DB_TYPE") == "postgres", "needs tests/storage.py")
class MoveOverClickHouse(unittest.TestCase):
    def move(self, binary):
        clickhouse(f"DROP DATABASE IF EXISTS {DATABASES['CLICKHOUSE_DATABASE']} SYNC", database="default")
        clickhouse(f"CREATE DATABASE {DATABASES['CLICKHOUSE_DATABASE']}", database="default")
        postgres("DROP SCHEMA public CASCADE; CREATE SCHEMA public")
        with tempfile.TemporaryDirectory() as d:
            directory, key = Path(d), secrets.token_hex(32)
            with serve(binary, directory, key):
                pass
            rows = Rows()
            legacy(rows)
            for table, row in rows.rows:
                clickhouse(f"INSERT INTO {table} FORMAT JSONEachRow", json.dumps(row).encode())
            env = dict(V2_MOVE_OVER="true", V2_MOVE_OVER_OLDEST=(DAY - timedelta(days=3)).strftime("%Y-%m-%d"))
            with serve(binary, directory, key, settings=env):
                for _ in range(600):
                    states = sorted(tuple(line.split("|")) for line in
                                    postgres("SELECT source_table, day, state FROM v2_move_over_days").split())
                    if states == DONE:
                        break
                    time.sleep(.05)
                else:
                    raise AssertionError(f"move-over did not finish: {states}")
        dumped = {}
        for table in TABLES:
            text = clickhouse(f"SELECT * EXCEPT (recorded_at), toString(recorded_at) AS at FROM {table} FORMAT JSONEachRow")
            dumped[table] = sorted(json.dumps({k: v for k, v in json.loads(line).items()
                                               if k not in ("span_version", "inserted_at")}, sort_keys=True)
                                   for line in text.splitlines())
        return dumped

    def test_move(self):
        rows = self.move(os.environ["SERVER"])
        self.assertEqual(len(rows["spans_v2"]), 7)
        self.assertEqual(len(rows["exceptions_v2"]), 3)
        if go := os.getenv("GO_SERVER"):
            self.assertEqual(self.move(go), rows)


@unittest.skipUnless(os.getenv("TEST_TELEMETRY") == "duckdb" and shutil.which("duckdb"), "needs DuckDB and its client")
class MoveOverDuckDB(unittest.TestCase):
    def move(self, binary):
        def query(sql, data=None):
            return subprocess.run(["duckdb", "-json", str(directory / "traceway_telemetry.duckdb"), sql], check=True,
                                  input=data, capture_output=True, text=True).stdout

        with tempfile.TemporaryDirectory() as d:
            directory, key = Path(d), secrets.token_hex(32)
            with serve(binary, directory, key):
                pass
            rows = Rows()
            legacy(rows)
            for table, row in rows.rows:
                columns = ",".join(row)
                values = ",".join("?" if v is None else "'" + str(v).replace("'", "''") + "'" for v in row.values())
                query(f"INSERT INTO {table}({columns}) VALUES ({values.replace('?', 'NULL')})")
            env = dict(V2_MOVE_OVER="true", V2_MOVE_OVER_OLDEST=(DAY - timedelta(days=3)).strftime("%Y-%m-%d"))
            with serve(binary, directory, key, settings=env):
                for _ in range(400):
                    with closing(sqlite3.connect(directory / "traceway.db")) as main:
                        states = sorted(main.execute("SELECT source_table, day, state FROM v2_move_over_days"))
                    if states == DONE:
                        break
                    time.sleep(.05)
                else:
                    raise AssertionError(f"move-over did not finish: {states}")
            return {table: sorted(json.dumps(row, sort_keys=True) for row in json.loads(query(f"SELECT * FROM {table}")))
                    for table in TABLES}

    def test_move(self):
        rows = self.move(os.environ["SERVER"])
        self.assertEqual({table: len(rows[table]) for table in TABLES},
                         dict(endpoints_v2=2, tasks_v2=2, ai_traces_v2=1, exceptions_v2=3, spans_v2=7))
        if go := os.getenv("GO_SERVER"):
            self.assertEqual(self.move(go), rows)


@unittest.skipUnless(DATABASES.get("DB_TYPE") == "postgres", "needs tests/storage.py")
class RollupRepair(unittest.TestCase):
    """METRIC_ROLLUP_REPAIR merges rollup rows whose tag maps were written in another order."""

    def repair(self, binary):
        clickhouse(f"DROP DATABASE IF EXISTS {DATABASES['CLICKHOUSE_DATABASE']} SYNC", database="default")
        clickhouse(f"CREATE DATABASE {DATABASES['CLICKHOUSE_DATABASE']}", database="default")
        postgres("DROP SCHEMA public CASCADE; CREATE SCHEMA public")
        with tempfile.TemporaryDirectory() as d:
            directory, key = Path(d), secrets.token_hex(32)
            with serve(binary, directory, key):
                pass
            for table, bucket in (("metric_points_1h", "toStartOfHour"), ("metric_points_1d", "toStartOfDay")):
                for tags, value in (("map('a','2','b','1')", 1), ("map('b','1','a','2')", 2), ("map('b','1','a','2')", 4)):
                    clickhouse(f"""INSERT INTO {table} (project_id,name,tags,recorded_at,min_val,max_val,sum_val,count_val)
                        SELECT toUUID('{PROJECT}'), 'cpu', {tags}, {bucket}(now() - INTERVAL 2 DAY),
                        minState(toFloat64({value})), maxState(toFloat64({value})), sumState(toFloat64({value})), countState()""")
            with serve(binary, directory, key, settings=dict(METRIC_ROLLUP_REPAIR="true")):
                for _ in range(600):
                    left = sum(int(clickhouse(f"SELECT count() FROM {t} WHERE tags != mapSort(tags)"))
                               for t in ("metric_points_1h", "metric_points_1d"))
                    staged = int(clickhouse("SELECT count() FROM system.tables WHERE database = currentDatabase() AND name LIKE '%_tag%'"))
                    if not left and not staged:
                        break
                    time.sleep(.1)
                else:
                    raise AssertionError(f"{left} unsorted rows and {staged} staging tables are left")
        return {t: clickhouse(f"""SELECT toString(tags), minMerge(min_val), maxMerge(max_val), sumMerge(sum_val), countMerge(count_val)
                    FROM {t} GROUP BY tags ORDER BY 1 FORMAT TSVRaw""") for t in ("metric_points_1h", "metric_points_1d")}

    def test_repair(self):
        merged = self.repair(os.environ["SERVER"])
        for table, rows in merged.items():
            self.assertEqual(rows, "{'a':'2','b':'1'}\t1\t4\t7\t3\n", table)
        if go := os.getenv("GO_SERVER"):
            self.assertEqual(self.repair(go), merged)


if __name__ == "__main__":
    unittest.main()
