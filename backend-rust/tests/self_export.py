"""A self-monitored process still needs its own HTTP listener during shutdown."""
import os
from pathlib import Path
import secrets
import sqlite3
import tempfile
import unittest
from contextlib import closing

from server import serve


class SelfExport(unittest.TestCase):
    def test_self(self):
        path=Path(self.enterContext(tempfile.TemporaryDirectory()))
        cfg=path/'bootstrap.yml'
        cfg.write_text("""organization: {name: Shop}
users: [{email: test@example.com, role: owner, password: test-1234}]
projects: [{name: Store, token: checkout-1234567}]
""")
        with serve(os.environ['SERVER'],path,secrets.token_hex(32),settings={
                   'BOOTSTRAP_FILE':str(cfg),'OTEL_SERVICE_NAME':'self',
                   'MONITORING_TRACEWAY_URL':'checkout-1234567@http://127.0.0.1:{port}'}) as c:
            c.call('GET','password-reset/single-use-secret')
        with closing(sqlite3.connect(path/'traceway_telemetry.db')) as db:
            rows=db.execute("SELECT endpoint FROM endpoints_v2 WHERE server_name='self'").fetchall()
            self.assertEqual(rows.count(('GET /api/password-reset/:token',)),1,rows)
            self.assertFalse(any('otel/v1' in path for (path,) in rows),rows)


if __name__=='__main__':
    unittest.main()
