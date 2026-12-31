"""Use an independent local Traceway instance as the OTLP collector."""
import sqlite3
import time
import unittest
from contextlib import closing

from otlp_sink import Sink
from server import fresh,logs,TRACE


class SelfMonitor(unittest.TestCase):
    def test_requests(self):
        sink=self.enterContext(fresh())
        sink.register()
        url=f"{sink.ingest}@http://127.0.0.1:{sink.conn.port}/api/report"
        with fresh(MONITORING_TRACEWAY_URL=url,OTEL_SERVICE_NAME='observed') as c:
            c.register()
            c.call("GET","projects",headers={"traceparent":f"00-{TRACE}-eeeeeeeeeeeeeeee-00"})
            c.call("GET","password-reset/not-a-real-token")
            c.call("POST","otel/v1/logs",logs(3),token=c.ingest)
            c.call("POST","otel/v1/logs",logs(3),token=sink.ingest,status=401)
            c.call("POST","otel/v1/opamp",b"bad",token=c.ingest,status=415)
        with closing(sqlite3.connect(sink.directory/"traceway_telemetry.db")) as db:
            rows=db.execute("select endpoint,server_name,status_code,trace_id from endpoints_v2").fetchall()
            self.assertIn(('GET /api/projects','observed',200,TRACE),rows)
            paths=[r[0] for r in rows]
            self.assertEqual(paths.count('POST /api/otel/v1/logs'),1,rows)
            self.assertNotIn('POST /api/otel/v1/opamp',paths)
            self.assertIn('GET /api/password-reset/:token',paths)
            self.assertNotIn('not-a-real-token',str(db.execute('select * from spans_v2').fetchall()))
            self.assertGreater(db.execute("select count(*) from log_records where service_name='observed'").fetchone()[0],0)
            metrics=dict(db.execute("select name,max(value) from metric_points group by name"))
            self.assertEqual(metrics.get('traceway.ingest.logs.received'),3)
            self.assertEqual(metrics.get('traceway.ingest.logs.accepted'),3)

    def test_an_instance_that_is_away_for_a_moment(self):
        """What was refused with a 503 is sent again."""
        sink = Sink()
        self.addCleanup(sink.close)
        with fresh(MONITORING_TRACEWAY_URL=f"token@http://127.0.0.1:{sink.port}/api/report") as c:
            sink.refuse = 3
            c.register()
            c.call("GET","password-reset/first")
            deadline = time.time()+25
            while not any("password-reset" in str(span) for span in list(sink.spans)):
                self.assertLess(time.time(),deadline,"the spans were lost")
                time.sleep(.2)
            self.assertLessEqual(sink.refuse,0)


if __name__=="__main__":
    unittest.main()
